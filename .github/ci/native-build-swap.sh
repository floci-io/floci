#!/usr/bin/env bash
# Grows the runner's swap before a native build.
#
# native-image needs about 11 GB of heap for Floci, and its builder uses about 3 GB more outside the
# heap. On a 16 GB runner that leaves nothing for the system: an uncapped arm64 build peaked at
# 15.6 GB RSS and the runner was killed ("The runner has received a shutdown signal"). The heap is
# capped (quarkus.native.native-image-xmx), so the GC never works out of swap; swap only gives the
# off-heap overflow somewhere to go instead of taking the runner down.
#
# Best effort: it never fails the job. Usage: native-build-swap.sh [target-gib], default 8.
set -uo pipefail

target_gib="${1:-8}"
# The x64 runners mount a large temporary disk at /mnt; elsewhere the swap file goes on the root disk.
if [ -d /mnt ] && mountpoint -q /mnt; then
  swapfile=/mnt/native-build.swap
else
  swapfile=/native-build.swap
fi

current_kib=$(awk '/^SwapTotal:/ {print $2}' /proc/meminfo)
want_kib=$((target_gib * 1024 * 1024))
echo "Memory before: $(awk '/^MemTotal:/ {print $2}' /proc/meminfo) KiB RAM, ${current_kib} KiB swap"
if [ "${current_kib}" -ge "${want_kib}" ]; then
  echo "Swap already at least ${target_gib} GiB."
  exit 0
fi

# Keep 12 GiB of the disk for the build itself (Maven repository, native-image output, Docker).
dir=$(dirname "${swapfile}")
free_kib=$(df -Pk "${dir}" | awk 'NR == 2 {print $4}')
add_kib=$((want_kib - current_kib))
room_kib=$((free_kib - 12 * 1024 * 1024))
if [ "${room_kib}" -lt "${add_kib}" ]; then
  add_kib=${room_kib}
fi
if [ "${add_kib}" -lt $((1024 * 1024)) ]; then
  echo "::warning title=native build swap::Only ${free_kib} KiB free on ${dir}; swap left at ${current_kib} KiB."
  exit 0
fi

add_mib=$((add_kib / 1024))
if sudo fallocate -l "${add_mib}M" "${swapfile}" 2>/dev/null \
  || sudo dd if=/dev/zero of="${swapfile}" bs=1M count="${add_mib}" status=none; then
  sudo chmod 600 "${swapfile}" \
    && sudo mkswap "${swapfile}" >/dev/null \
    && sudo swapon "${swapfile}" \
    || echo "::warning title=native build swap::Could not enable ${swapfile}."
else
  echo "::warning title=native build swap::Could not create ${swapfile}."
fi
swapon --show || true
echo "Swap after: $(awk '/^SwapTotal:/ {print $2}' /proc/meminfo) KiB"
exit 0
