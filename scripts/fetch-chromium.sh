#!/usr/bin/env bash
# The headless Chromium the brain reads hard pages with (owner: "bundle a small chromium"): Google's chrome-headless-shell
# for Linux x64 from Chrome for Testing, into chromium/ (not committed). Javy's installer links it into its data/.
set -euo pipefail
cd "$(dirname "$0")/.."
version="${1:-159.0.8154.112}"
url="https://storage.googleapis.com/chrome-for-testing-public/$version/linux64/chrome-headless-shell-linux64.zip"
mkdir -p chromium
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
curl -fL --progress-bar -o "$tmp/shell.zip" "$url"
rm -rf chromium/chrome-headless-shell-linux64
unzip -q "$tmp/shell.zip" -d chromium
echo "$version" > chromium/VERSION
echo "chrome-headless-shell $version in $(pwd)/chromium ($(du -sh chromium | cut -f1))"
