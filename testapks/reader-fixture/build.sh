#!/bin/bash
# Rebuilds reader-fixture.apk with javac, D8 and aapt2; unsigned: apksim does not check. The APK is committed so
# scripts/screenreader-check.py needs no Android SDK.
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
BT="$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
OUT="$(mktemp -d)"
trap 'rm -rf "$OUT"' EXIT
mkdir -p "$OUT/classes" "$OUT/dex"
javac --release 11 -nowarn -cp "$ANDROID_JAR" -d "$OUT/classes" $(find "$HERE/src" -name "*.java")
(cd "$OUT/classes" && jar cf "$OUT/in.jar" .)
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 --release --min-api 26 --lib "$ANDROID_JAR" --output "$OUT/dex" "$OUT/in.jar"
"$BT/aapt2" link -o "$OUT/reader-fixture.apk" -I "$ANDROID_JAR" --manifest "$HERE/AndroidManifest.xml"
(cd "$OUT/dex" && zip -q -X "$OUT/reader-fixture.apk" classes.dex)
cp "$OUT/reader-fixture.apk" "$HERE/reader-fixture.apk"
echo "wrote reader-fixture.apk, build-tools $(basename "$BT")"
