#!/bin/bash
# Rebuilds credentials-fixture-plain.apk and credentials-fixture-play.apk with the test app's Gradle wrapper; both are
# committed so scripts/credentials-check.py needs no Android SDK.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
export ANDROID_HOME="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
"$HERE/../composeapp/gradlew" -p "$HERE" assembleRelease --no-daemon --console=plain
for f in plain play; do cp "$HERE/build/outputs/apk/$f/release/credentials-fixture-$f-release.apk" "$HERE/credentials-fixture-$f.apk"; done
ls -l "$HERE"/*.apk
