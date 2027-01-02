"""What the pages of an AWS user guide say, copied as they stand, for a fetcher vendoring the guide whole.

A fetcher vendoring a guide keeps every statement a reading of it may need, not only the one its first reading takes,
so that a later reading of the same guide reads what is already vendored (`corpus`):

- each paragraph, and each list item holding no paragraph of its own (`statements`), with the actions and condition
  keys it names in code;
- each list led by a paragraph ending in a colon (`lists`), with the lead, each item's text and the actions each item
  names in code;
- each code block (`blocks`), with the paragraph right before it, its text, and the JSON it holds where its text is a
  JSON document or a JSON object's members (`"attributeMappings": [...]`);
- each table (`tables`), with its header and its rows, each cell as its text reads.

Each carries the page and the section (the nearest heading before it, its id and title). A page is read from its main
body (`<div id="main-col-body">`) to its copyright footer, where it has them, leaving out the site's navigation and the
feedback text every page repeats. Nothing is written by hand here: a fetcher derives the structured fields it needs
from these, refusing a page that words them otherwise.
"""
from __future__ import annotations

import html
import json
import re
from collections.abc import Callable, Mapping
from concurrent.futures import ThreadPoolExecutor

from fetch_sns_source_keys import guide_pages

TAG_RE = re.compile(r"<[^>]+>")
COMMENT_RE = re.compile(r"<!--.*?-->", re.S)
HEADING_RE = re.compile(r'<h(?P<level>[1-6])\b[^>]*\bid="(?P<id>[^"]+)"[^>]*>(?P<title>.*?)</h(?P=level)>', re.S)
PARAGRAPH_RE = re.compile(r"<p\b[^>]*>(?P<body>(?:(?!</?p\b).)*)</p>", re.S)
ITEM_RE = re.compile(r"<li\b[^>]*>(?P<body>(?:(?!<li\b).)*?)</li>", re.S)
LED_LIST_RE = re.compile(r"<p\b[^>]*>(?P<lead>(?:(?!</?p\b).)*?:)\s*</p>\s*"
                         r"(?:<div class=\"(?:itemizedlist|orderedlist)\">\s*)?"
                         r"<(?P<kind>ul|ol)\b[^>]*>(?P<items>.*?)</(?P=kind)>", re.S)
BLOCK_RE = re.compile(r"<pre\b[^>]*>(?P<body>.*?)</pre>", re.S)
TABLE_RE = re.compile(r"<table\b[^>]*>(?P<body>.*?)</table>", re.S)
HEAD_RE = re.compile(r"<thead\b[^>]*>(?P<body>.*?)</thead>", re.S)
ROW_RE = re.compile(r"<tr\b[^>]*>(?P<body>.*?)</tr>", re.S)
CELL_RE = re.compile(r"<t[dh]\b[^>]*>(?P<body>.*?)</t[dh]>", re.S)
CODE_ACTION_RE = re.compile(r"<code\b[^>]*>\s*(?P<action>[a-z0-9-]+:[A-Za-z*][A-Za-z0-9*]*)\s*</code>")
MEMBERS_RE = re.compile(r'^\s*"[^"]+"\s*:')
BODY_START = '<div id="main-col-body">'
BODY_END = "<awsdocs-copyright"


def text(fragment: str) -> str:
    """A fragment of a page as its text reads: comments and tags dropped, nothing put in their place, entities read,
    spaces collapsed."""
    return re.sub(r"\s+", " ", html.unescape(TAG_RE.sub("", COMMENT_RE.sub("", fragment)))).strip()


def block_text(fragment: str) -> str:
    """A code block as its text reads: comments and tags dropped, entities read, its lines kept."""
    return html.unescape(TAG_RE.sub("", COMMENT_RE.sub("", fragment))).strip()


def block_json(written: str) -> object | None:
    """The JSON a code block holds: a JSON document, or the members of a JSON object (`"key": value, ...`), read as
    that object; None for any other text."""
    for candidate in (written, "{" + written + "}" if MEMBERS_RE.match(written) else None):
        if candidate is None:
            continue
        try:
            return json.loads(candidate)
        except ValueError:
            continue
    return None


def _sections(page: str) -> list[tuple[int, str, str]]:
    return [(found.start(), found.group("id"), text(found.group("title"))) for found in HEADING_RE.finditer(page)]


def _section(sections: list[tuple[int, str, str]], at: int) -> dict:
    before = [section for section in sections if section[0] <= at]
    return {"section": before[-1][1], "heading": before[-1][2]} if before else {"section": None, "heading": None}


def _actions(fragment: str) -> list[str]:
    return list(dict.fromkeys(found.group("action") for found in CODE_ACTION_RE.finditer(fragment)))


def statements(page: str, url: str) -> list[dict]:
    """Each paragraph of the page, and each list item holding no paragraph of its own (whose paragraph is read once,
    as a paragraph), with the actions and condition keys it names in code, in its order. A statement with no text is
    no statement."""
    sections = _sections(page)
    found = []
    for pattern in (PARAGRAPH_RE, ITEM_RE):
        for match in pattern.finditer(page):
            if pattern is ITEM_RE and PARAGRAPH_RE.search(match.group("body")):
                continue
            said = text(match.group("body"))
            if said:
                found.append((match.start(), {"page": url, **_section(sections, match.start()), "text": said,
                                              "actions": _actions(match.group("body"))}))
    return [entry for _, entry in sorted(found, key=lambda pair: pair[0])]


def lists(page: str, url: str) -> list[dict]:
    """Each list of the page led by a paragraph ending in a colon, with the lead, and each item's text and the actions
    it names in code."""
    sections = _sections(page)
    return [{"page": url, **_section(sections, found.start()), "lead": text(found.group("lead")),
             "items": [{"text": text(item.group("body")), "actions": _actions(item.group("body"))}
                       for item in ITEM_RE.finditer(found.group("items"))]}
            for found in LED_LIST_RE.finditer(page)]


def blocks(page: str, url: str) -> list[dict]:
    """Each code block of the page, with the paragraph right before it, its text, and the JSON it holds."""
    sections = _sections(page)
    found = []
    for match in BLOCK_RE.finditer(page):
        leads = list(PARAGRAPH_RE.finditer(page, 0, match.start()))
        written = block_text(match.group("body"))
        held = block_json(written)
        found.append({"page": url, **_section(sections, match.start()),
                      "lead": text(leads[-1].group("body")) if leads else None, "text": written,
                      **({"json": held} if held is not None else {})})
    return found


def tables(page: str, url: str) -> list[dict]:
    """Each table of the page, with its header and its rows, each cell as its text reads."""
    sections = _sections(page)
    found = []
    for match in TABLE_RE.finditer(page):
        body = match.group("body")
        head = HEAD_RE.search(body)
        header = [text(cell.group("body")) for cell in CELL_RE.finditer(head.group("body"))] if head else []
        rows = [[text(cell.group("body")) for cell in CELL_RE.finditer(row.group("body"))]
                for row in ROW_RE.finditer(HEAD_RE.sub("", body))]
        found.append({"page": url, **_section(sections, match.start()), "header": header,
                      "rows": [row for row in rows if row]})
    return found


def body(page: str) -> str:
    """The page's main body, up to its copyright footer; the whole page where it marks neither."""
    start = page.find(BODY_START)
    end = page.find(BODY_END, max(start, 0))
    return page[start if start >= 0 else 0:end if end >= 0 else len(page)]


def corpus(pages: Mapping[str, str]) -> dict:
    """What every page of a guide says (`statements`, `lists`, `blocks`, `tables`), pages in their order, each read
    from its main body (`body`)."""
    return {kind: [entry for url, page in pages.items() for entry in read(body(page), url)]
            for kind, read in (("statements", statements), ("lists", lists), ("blocks", blocks), ("tables", tables))}


def one(pattern: re.Pattern[str], said: list[str], what: str) -> re.Match[str]:
    """The match of `pattern` in the one statement of `said` it is found in; more or none is a reworded guide."""
    found = [match for match in (pattern.search(paragraph) for paragraph in said) if match]
    if len(found) != 1:
        raise ValueError(f"the guide says {what} in {len(found)} places, not one: it was reworded")
    return found[0]


def led(held: dict, lead: re.Pattern[str] | str, what: str) -> dict:
    """The one list of the corpus `held` whose lead is `lead` (or that `lead` is found in)."""
    found = [listed for listed in held["lists"]
             if (lead.search(listed["lead"]) if isinstance(lead, re.Pattern) else listed["lead"] == lead)]
    if len(found) != 1:
        raise ValueError(f"the guide leads {len(found)} lists of {what}, not one: it was reworded")
    return found[0]


def blocks_led(held: dict, lead: re.Pattern[str] | str) -> list[dict]:
    """The code blocks of the corpus `held` whose lead is `lead` (or that `lead` is found in), in their order."""
    return [found for found in held["blocks"] if found["lead"] is not None
            and (lead.search(found["lead"]) if isinstance(lead, re.Pattern) else found["lead"] == lead)]


def block(held: dict, lead: re.Pattern[str] | str, what: str) -> dict:
    """The one code block of the corpus `held` whose lead is `lead` (or that `lead` is found in)."""
    found = blocks_led(held, lead)
    if len(found) != 1:
        raise ValueError(f"the guide gives {len(found)} blocks of {what}, not one: it was reworded")
    return found[0]


def policy(found: dict) -> list[dict]:
    """The statements a policy of a code block of the corpus allows, each with its actions and resources as the block
    gives them; a block that is no JSON, or allows no action, is a reworded guide."""
    try:
        document = json.loads(found["text"])
    except json.JSONDecodeError as e:
        raise ValueError(f"{found['page']} gives a policy that is no JSON ({e})") from e
    statements = [{"actions": _listed(statement.get("Action")), "resources": _listed(statement.get("Resource"))}
                  for statement in document.get("Statement") or [] if statement.get("Effect") == "Allow"]
    if not statements or any(not all(isinstance(action, str) and ":" in action for action in statement["actions"])
                             for statement in statements):
        raise ValueError(f"{found['page']} gives a policy allowing no action")
    return statements


def _listed(value) -> list:
    return value if isinstance(value, list) else [value]


def fetch_guide(guide: str, fetch: Callable[[str], str]) -> dict[str, str]:
    """Each page of the guide at `guide`, by URL, every page its table of contents lists, in its order."""
    urls = guide_pages(fetch(guide + "toc-contents.json"), guide)
    with ThreadPoolExecutor(max_workers=8) as pool:
        return dict(zip(urls, pool.map(fetch, urls), strict=True))


def dumps(document: dict) -> str:
    """The text of a vendored guide's file: `document` as JSON with every character past ASCII escaped, as
    `vendored_sources` writes its files, so a guide's em-dashes and other punctuation reach no file as the glyph
    (AGENTS.md keeps em-dashes out of the repository) while loading it gives the guide's text as it stands."""
    return json.dumps(document, indent=1) + "\n"
