#!/usr/bin/env bash
# Build wonder-airdrop-gate-v1.0.zip (KernelSU module: module.prop + service.sh at zip root).
set -euo pipefail
cd "$(dirname "$0")"

OUT="wonder-airdrop-gate-v1.0.zip"

chmod 755 service.sh

# Pin mtimes so repeated builds produce a byte-identical archive.
touch -t 202601010000 module.prop service.sh

rm -f "$OUT"
zip -X -q "$OUT" module.prop service.sh

echo "built $OUT"
if command -v shasum >/dev/null 2>&1; then
  shasum -a 256 "$OUT"
else
  sha256sum "$OUT"
fi
