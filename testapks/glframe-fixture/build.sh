#!/bin/bash
# Rebuilds glframe-fixture.apk with javac, D8 and aapt2; unsigned: apksim does not check. The APK is committed so
# scripts/kept-frame-check.py needs no Android SDK.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/classes" "$OUT/dex"
javac --release 17 -nowarn -cp "$ANDROID_JAR" -d "$OUT/classes" $(find "$HERE/src" -name "*.java")
(cd "$OUT/classes" && jar cf "$OUT/in.jar" .)
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 29 --lib "$ANDROID_JAR" --output "$OUT/dex" "$OUT/in.jar"
"$BT/aapt2" link -o "$OUT/glframe-fixture.apk" -I "$ANDROID_JAR" --manifest "$HERE/AndroidManifest.xml"
(cd "$OUT/dex" && zip -q -X "$OUT/glframe-fixture.apk" classes.dex)
cp "$OUT/glframe-fixture.apk" "$HERE/glframe-fixture.apk"
echo "wrote glframe-fixture.apk, build-tools $(basename "$BT")"
