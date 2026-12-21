#!/usr/bin/env bash
# Builds the compressed Btrfs fixtures BtrfsCompressedFixtureTest reads:
# disk-engine/src/test/resources/btrfs/{zlib,lzo,zstd}.img.gz, one per algorithm.
#
# Each image holds the same two files, made here from `seq` and `printf` so the content
# can be rebuilt anywhere: text.txt (245 KB, three compressed extents) and inline.txt
# (2,700 bytes, a compressed inline extent). The test checks their SHA-256, so a change
# to either line below needs the hashes in the test changed too.
#
# Committed rather than built by the test because `mkfs.btrfs --compress` is recent
# (btrfs-progs 6.13); CI's Ubuntu has 6.6, which makes only uncompressed images.
# Needs: mkfs.btrfs with --rootdir and --compress, btrfs (for check), gzip. No root.
set -euo pipefail
cd "$(dirname "$0")/.."
out=disk-engine/src/test/resources/btrfs
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/src" "$out"
seq -f "%g lines of a compressed Btrfs fixture" 1 6000 > "$work/src/text.txt"
for _ in $(seq 150); do printf 'inline compressed '; done > "$work/src/inline.txt"
for c in zlib lzo zstd; do
    mkfs.btrfs -q -f -L fixture --rootdir "$work/src" --compress "$c" --shrink "$work/$c.img" >/dev/null
    btrfs check "$work/$c.img" >/dev/null
    gzip -9 -n -c "$work/$c.img" > "$out/$c.img.gz"
done
mkfs.btrfs --version | head -1 > "$out/VERSION"
sha256sum "$work/src/text.txt" "$work/src/inline.txt" | sed "s|$work/src/||"
