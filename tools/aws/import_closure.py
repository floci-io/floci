#!/usr/bin/env python3
"""Print the modules the given scripts import, at any depth, the scripts included; or, with --importers, the modules
under tools/ that import any of the given modules, at any depth, those included: the modules a drift check covers
beside its vendored files and tests (Makefile, the paths above iam-data-verify).

A generator reads its sources through the modules it imports, and they through theirs, so a change to any of them can
change what the generator writes. Each module's imports are read from its source with ast: an import inside a function
counts, as one at the top does, and a name that is no module beside the importing one (the standard library, botocore)
is left out. A module that puts another directory on `sys.path` imports from that one too, as tools/slr's scripts read
tools/aws's helpers. Tests (`test_*.py`) import what they test and are no module's importer. Paths are printed
relative to the repository root, one per line, sorted.

Run from the repository root:
    python3 tools/aws/import_closure.py tools/aws/regen_iam_authorized_actions.py
    python3 tools/aws/import_closure.py --importers tools/aws/vendored_sources.py
"""
from __future__ import annotations

import ast
import re
import sys
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
TOOLS = REPO_ROOT / "tools"
# A line an import can be on, and the words on it: every name a module may import is among them, and ast decides.
IMPORT_LINE_RE = re.compile(r"^[^\n]*\bimport\b[^\n]*$", re.M)
WORD_RE = re.compile(r"\w+")


def statements(nodes: list[ast.AST]):
    """Every statement of `nodes` and of the bodies nested in them, at any depth (an import is a statement, so it is
    among them wherever in the source it is), without walking any expression."""
    for node in nodes:
        yield node
        for _, value in ast.iter_fields(node):
            if isinstance(value, list):
                yield from statements([item for item in value
                                       if isinstance(item, (ast.stmt, ast.excepthandler, ast.match_case))])


def imported_names(tree: ast.Module) -> set[str]:
    """The top-level name of every module a source imports, wherever in it the import is."""
    names: set[str] = set()
    for node in statements(tree.body):
        if isinstance(node, ast.Import):
            names.update(alias.name.split(".")[0] for alias in node.names)
        elif isinstance(node, ast.ImportFrom) and node.module and node.level == 0:
            names.add(node.module.split(".")[0])
    return names


def search_directories(module: Path, tree: ast.Module) -> list[Path]:
    """The directories a module imports from: its own, and each one it puts on `sys.path` as a path relative to its
    own file (`sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "aws"))`), given there or by a name the
    module assigns it at its top (tools/rename's `PARTITION_TOOL`)."""
    assigned = {node.targets[0].id: node.value for node in tree.body
                if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name)}
    directories = [module.parent]
    for node in statements(tree.body):
        call = node.value if isinstance(node, ast.Expr) else None
        if not (isinstance(call, ast.Call) and isinstance(call.func, ast.Attribute)
                and call.func.attr == "insert" and ast.unparse(call.func.value) == "sys.path" and len(call.args) == 2):
            continue
        directory = relative_directory(module, call.args[1], assigned)
        if directory is not None:
            directories.append(directory)
    return directories


def relative_directory(module: Path, expression: ast.expr, assigned: dict[str, ast.expr]) -> Path | None:
    """The directory `str(Path(__file__).resolve().parents[N] / "name" ...)` names for `module`, written there or as
    a name `assigned` holds; None for any other expression, which names nothing this reader can tell."""
    if isinstance(expression, ast.Call) and ast.unparse(expression.func) == "str" and len(expression.args) == 1:
        expression = expression.args[0]
    if isinstance(expression, ast.Name) and expression.id in assigned:
        expression = assigned[expression.id]
    parts: list[str] = []
    while isinstance(expression, ast.BinOp) and isinstance(expression.op, ast.Div):
        if not (isinstance(expression.right, ast.Constant) and isinstance(expression.right.value, str)):
            return None
        parts.insert(0, expression.right.value)
        expression = expression.left
    if not (isinstance(expression, ast.Subscript)
            and ast.unparse(expression.value) == "Path(__file__).resolve().parents"
            and isinstance(expression.slice, ast.Constant) and isinstance(expression.slice.value, int)):
        return None
    return module.parents[expression.slice.value].joinpath(*parts)


def imports_of(module: Path, deleted: frozenset[Path] = frozenset()) -> list[Path]:
    """The modules `module` imports that are files, or of `deleted`, each found in the first directory it imports from
    that has it: a module still importing one a change deletes imports it, and fails on it."""
    tree = ast.parse(module.read_text(encoding="utf-8"), filename=str(module))
    directories = search_directories(module, tree)
    found = []
    for name in sorted(imported_names(tree)):
        for directory in directories:
            candidate = (directory / f"{name}.py").resolve()
            if candidate.is_file() or candidate in deleted:
                found.append(candidate)
                break
    return found


def closure(scripts: list[Path]) -> list[Path]:
    """Every module the scripts import, at any depth, the scripts included, as absolute paths."""
    found: set[Path] = set()
    pending = [script.resolve() for script in scripts]
    while pending:
        module = pending.pop()
        if module in found:
            continue
        if not module.is_file():
            raise ValueError(f"{module} is no file")
        found.add(module)
        pending.extend(imports_of(module))
    return sorted(found)


def importers(modules: list[Path], scope: Path = TOOLS) -> list[Path]:
    """Every module under `scope` but a test that imports one of `modules`, at any depth, `modules` included, as
    absolute paths. A module of `modules` that is no file, one a change deletes, is imported by each module still
    importing it, which fails on it. Only a module whose source has a name after an `import` or a `from` can import a
    module of that name, so only those are parsed, where ast reads what they import."""
    named_by: dict[str, set[Path]] = {}
    for module in sorted(scope.rglob("*.py")):
        if module.name.startswith("test_"):
            continue
        lines = IMPORT_LINE_RE.findall(module.read_text(encoding="utf-8"))
        for name in {word for line in lines for word in WORD_RE.findall(line)}:
            named_by.setdefault(name, set()).add(module.resolve())
    deleted = frozenset(module.resolve() for module in modules if not module.is_file())
    parsed: dict[Path, list[Path]] = {}
    found: set[Path] = set()
    pending = [module.resolve() for module in modules]
    while pending:
        module = pending.pop()
        if module in found:
            continue
        found.add(module)
        for candidate in sorted(named_by.get(module.stem, set()) - found):
            if candidate not in parsed:
                parsed[candidate] = imports_of(candidate, deleted)
            if module in parsed[candidate]:
                pending.append(candidate)
    return sorted(found)


def main(argv: list[str]) -> int:
    reverse = bool(argv) and argv[0] == "--importers"
    paths = argv[1:] if reverse else argv
    if not paths:
        print("usage: import_closure.py [--importers] <module>...", file=sys.stderr)
        return 2
    given = [REPO_ROOT / path for path in paths]
    for module in importers(given) if reverse else closure(given):
        print(module.relative_to(REPO_ROOT))
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
