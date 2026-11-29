#!/usr/bin/env bash
# Writes <dist>/sha256sums.txt for a release: the binaries staged in <dist> plus every binary the
# release already carries (downloaded into <existing>) that <dist> does not replace.
#
#   release-binaries-sums.sh <existing> <dist>
#
# The existing binaries are first checked against the release's current sha256sums.txt, so a
# backfill never vouches for a file the release did not already sign: an existing binary that is
# missing from that file, or does not match it, stops the publish. With nothing in <existing> (a tag
# run) the result is plain `sha256sum floci-aws-*` over <dist>, as before.
set -euo pipefail

EXISTING=${1:?usage: release-binaries-sums.sh <existing> <dist>}
DIST=${2:?usage: release-binaries-sums.sh <existing> <dist>}

binaries() {
    find "$1" -maxdepth 1 -type f -name 'floci-aws-*' ! -name '*.sigstore.json' -exec basename {} \; | sort
}

existing=$(binaries "$EXISTING")
lines=()
if [ -n "$existing" ]; then
    if [ ! -f "$EXISTING/sha256sums.txt" ]; then
        echo "::error::the release has binaries but no sha256sums.txt; it cannot be extended safely" >&2
        exit 1
    fi
    while IFS= read -r name; do
        grep -qE "^[0-9a-f]{64}  $name\$" "$EXISTING/sha256sums.txt" \
            || { echo "::error::$name is attached but not listed in the release's sha256sums.txt" >&2; exit 1; }
    done <<< "$existing"
    (cd "$EXISTING" && sha256sum --ignore-missing -c sha256sums.txt) >&2
    while IFS= read -r name; do
        [ -e "$DIST/$name" ] && continue
        lines+=("$(grep -E "^[0-9a-f]{64}  $name\$" "$EXISTING/sha256sums.txt")")
    done <<< "$existing"
fi

while IFS= read -r name; do
    [ -n "$name" ] && lines+=("$(cd "$DIST" && sha256sum "$name")")
done <<< "$(binaries "$DIST")"

[ ${#lines[@]} -gt 0 ] || { echo "::error::no binaries to list" >&2; exit 1; }
printf '%s\n' "${lines[@]}" | sort -k2 > "$DIST/sha256sums.txt"
cat "$DIST/sha256sums.txt"
