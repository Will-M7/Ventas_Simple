#!/usr/bin/env bash
set -Eeuo pipefail
ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"
mkdir -p scripts/.logs
exec 9>scripts/.logs/lan.lock
flock -n 9 || { echo 'Otro arranque/parada LAN está en curso.' >&2; exit 1; }
node scripts/lan-runtime.mjs stop
