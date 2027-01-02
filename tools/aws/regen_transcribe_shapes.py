#!/usr/bin/env python3
"""Vendor Transcribe vocabulary request constraints from botocore's Apache-2.0 service model.

TranscribeRequestShapes checks the vocabulary and vocabulary filter operations listed here through
RequestConstraintCheck using the model's types, required members, bounds, patterns and enums.

Run from anywhere in the repo:
    python3 tools/aws/regen_transcribe_shapes.py
    python3 tools/aws/regen_transcribe_shapes.py --check
"""
from __future__ import annotations

import sys
from pathlib import Path

import request_shapes

OUTPUT = request_shapes.REPO_ROOT / "src/main/resources/aws/transcribe-request-shapes.json"
MODEL = Path("transcribe/2017-10-26")

OPERATIONS = (
    "CreateMedicalVocabulary",
    "CreateVocabulary",
    "CreateVocabularyFilter",
    "DeleteMedicalVocabulary",
    "DeleteVocabulary",
    "DeleteVocabularyFilter",
    "GetMedicalVocabulary",
    "GetVocabulary",
    "GetVocabularyFilter",
    "ListMedicalVocabularies",
    "ListVocabularies",
    "ListVocabularyFilters",
    "UpdateMedicalVocabulary",
    "UpdateVocabulary",
    "UpdateVocabularyFilter",
)


def main(argv: list[str] | None = None) -> int:
    return request_shapes.main(argv, script=__file__, model=MODEL, output=OUTPUT,
                               description=__doc__, operations=OPERATIONS)


if __name__ == "__main__":
    sys.exit(main())
