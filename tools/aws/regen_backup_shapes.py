#!/usr/bin/env python3
"""Regenerate src/main/resources/aws/backup-request-shapes.json from botocore's Backup model.

AWS Backup refuses a request body member of the wrong JSON type before it validates anything, with the REST JSON
deserializer's SerializationException. The Java side (`BackupRequestShapes`) needs the body shapes to do the same, so
this script keeps only what that check reads: the input shape of every operation and, for every shape reachable from
one, its type and the shapes of its members, list elements or map values. A framework's name is a string there, which
is what keeps a number or a boolean from being stored as one, and a report plan's formats a list, which keeps a scalar
from being read as no formats and defaulted to CSV.

The model is botocore's `backup/2018-11-15/service-2.json` (Apache-2.0, https://github.com/boto/botocore). It is
located, in order, at `--botocore-data`, the `local/aws/botocore` checkout, then the installed `botocore` package,
which `requirements.txt` pins so CI regenerates the same bytes.

Run from anywhere in the repo:
    python3 tools/aws/regen_backup_shapes.py            # rewrite the vendored file in place
    python3 tools/aws/regen_backup_shapes.py --check    # exit 1 when the vendored file is stale
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/backup-request-shapes.json"
MODEL = Path("backup/2018-11-15")


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT, description=__doc__)


if __name__ == "__main__":
    sys.exit(main())
