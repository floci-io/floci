#!/usr/bin/env bash
# Copies a release's images from Docker Hub to public ECR by digest, and reports the digests to sign.
#
#   VERSION=2.6.0 release-images-mirror.sh
#
# For each variant (the native image, -baseline and -compat) it reads the digest that
# floci/floci:<version><suffix> points at and writes it to $GITHUB_OUTPUT as native-digest,
# baseline-digest and compat-digest before copying anything, so a signing job can still sign the
# Docker Hub images when a copy fails. It then points public.ecr.aws/floci/floci:<version><suffix>
# at that same digest, and moves latest<suffix> there too only when Docker Hub's latest<suffix>
# already points at it, so repairing an older release never moves `latest`.
#
# A copy is `docker buildx imagetools create`, a registry-to-registry copy of the index, every image
# and attestation manifest it references and their blobs: nothing is rebuilt and both registries
# serve the same digest. Public ECR has dropped a blob upload mid-push (2.6.0-compat, "The upload
# with id ... does not exist"), so each copy is retried; RETRY_DELAYS lists the waits in seconds.
#
# Exits non-zero when a variant is missing from Docker Hub or a copy still fails after its retries.
set -euo pipefail

VERSION=${VERSION:?VERSION is required (x.y.z)}
SOURCE=${SOURCE_REPO:-floci/floci}
MIRROR=${MIRROR_REPO:-public.ecr.aws/floci/floci}
DOCKER=${DOCKER:-docker}
read -ra DELAYS <<< "${RETRY_DELAYS:-15 30 60}"
OUT=${GITHUB_OUTPUT:-/dev/stdout}
SUMMARY=${GITHUB_STEP_SUMMARY:-/dev/null}

[[ $VERSION =~ ^[0-9]+\.[0-9]+\.[0-9]+$ ]] || { echo "::error::'$VERSION' is not a release version (x.y.z)" >&2; exit 1; }

digest_of() {
    "$DOCKER" buildx imagetools inspect "$1" --format '{{.Manifest.Digest}}' 2>/dev/null
}

copy() {
    local tag=$1 digest=$2 attempt=0
    while true; do
        if "$DOCKER" buildx imagetools create --tag "$MIRROR:$tag" "$SOURCE@$digest"; then
            return 0
        fi
        if [ "$attempt" -ge "${#DELAYS[@]}" ]; then
            echo "::error::could not copy $SOURCE@$digest to $MIRROR:$tag after $((attempt + 1)) attempts" >&2
            return 1
        fi
        echo "::warning::copy to $MIRROR:$tag failed; retrying in ${DELAYS[$attempt]}s" >&2
        sleep "${DELAYS[$attempt]}"
        attempt=$((attempt + 1))
    done
}

for variant in native baseline compat; do
    suffix=""
    [ "$variant" != native ] && suffix="-$variant"
    digest=$(digest_of "$SOURCE:$VERSION$suffix") \
        || { echo "::error::$SOURCE:$VERSION$suffix is not on Docker Hub" >&2; exit 1; }
    printf -v "digest_$variant" '%s' "$digest"
    echo "$variant-digest=$digest" >> "$OUT"
done

failed=0
{
    echo "### Images for $VERSION on $MIRROR"
    echo
} >> "$SUMMARY"
for variant in native baseline compat; do
    suffix=""
    [ "$variant" != native ] && suffix="-$variant"
    digest_var="digest_$variant"
    digest=${!digest_var}
    tags=("$VERSION$suffix")
    if [ "$(digest_of "$SOURCE:latest$suffix" || true)" = "$digest" ]; then
        tags+=("latest$suffix")
    fi
    for tag in "${tags[@]}"; do
        if copy "$tag" "$digest"; then
            echo "- \`$tag\`: \`$digest\`" >> "$SUMMARY"
        else
            echo "- \`$tag\`: copy failed" >> "$SUMMARY"
            failed=1
        fi
    done
done
exit "$failed"
