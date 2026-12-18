#!/usr/bin/env bash
# Pushes the committed version on main, waits for GitHub to publish it, and installs it on the phone.
# Run it from Git Bash after bumping the version, updating docs/release-notes.md and committing.
set -euo pipefail
cd "$(dirname "$0")/.."

APP=io.github.m0n0t0ne0ne.colophon
WORKFLOW="Build and release"
ADB=$(command -v adb || echo "${LOCALAPPDATA:-}/Android/Sdk/platform-tools/adb.exe")

[ "$(git branch --show-current)" = main ] || { echo "Switch to main first."; exit 1; }
[ -z "$(git status --porcelain)" ] || { echo "Commit your changes first."; exit 1; }
version=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
sha=$(git rev-parse HEAD)

git push origin main

echo "Waiting for GitHub to build $version"
run=
for _ in $(seq 30); do
  run=$(gh run list --workflow "$WORKFLOW" --commit "$sha" --limit 1 --json databaseId -q '.[0].databaseId')
  [ -n "$run" ] && break
  sleep 4
done
[ -n "$run" ] || { echo "No build started for $sha."; exit 1; }
if ! gh run watch "$run" --exit-status --interval 10 > /dev/null; then
  # Downloads in the build fail now and then, so a failed build gets one more try.
  echo "The build failed. Trying once more."
  gh run rerun "$run" --failed
  sleep 10
  gh run watch "$run" --exit-status --interval 10 > /dev/null || { gh run view "$run" --log-failed | tail -40; exit 1; }
fi

dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
gh release download "v$version" --pattern colophon.apk --dir "$dir"
echo "Published v$version"

"$ADB" get-state > /dev/null || { echo "v$version is published, but no single phone is connected, so it was not installed."; exit 1; }
# -r keeps the library and settings. Never uninstall to get past an error: that deletes them.
"$ADB" install -r "$dir/colophon.apk"
"$ADB" shell dumpsys package "$APP" | grep -q "versionName=$version" || { echo "The phone does not report $version."; exit 1; }
echo "Installed $version on the phone"
