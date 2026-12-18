#!/usr/bin/env bash
# CI: download official BRouter 1.7.10 release zip (MIT), extract routing-only jar.
set -euo pipefail
cd "$(dirname "$0")/.."
VER=1.7.10
URL="https://github.com/abrensch/brouter/releases/download/v${VER}/brouter-${VER}.zip"
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
curl -fL --retry 3 -o "$TMP/brouter.zip" "$URL"
unzip -q -o -j "$TMP/brouter.zip" "*/brouter-${VER}-ro.jar" -d app/libs
unzip -l "app/libs/brouter-${VER}-ro.jar" > "$TMP/list.txt"
grep -q 'btools/router/RoutingEngine.class' "$TMP/list.txt" || { echo "RoutingEngine missing in BRouter jar"; exit 1; }
ls -la app/libs/
