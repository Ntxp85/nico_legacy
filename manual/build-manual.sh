#!/bin/bash
# Manual APK build for Android 4.0.4 (API 15) - NicoICS v0.2 standalone.
# App code + BouncyCastle TLS (pure Java) shrunk by R8 to a single dex 035.
set -e
export JAVA_HOME=${JAVA_HOME:-$HOME/workspace/tools/jdk}
export PATH="$JAVA_HOME/bin:$PATH"
SDK=${ANDROID_HOME:-$HOME/workspace/tools/android-sdk}
BT=$SDK/build-tools/34.0.0
AJAR=$SDK/platforms/android-34/android.jar
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$ROOT/manual/work
LIBS=$ROOT/manual/libs
rm -rf "$WORK"; mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex"
BC_CP=$LIBS/bctls-jdk15on-1.70.jar:$LIBS/bcprov-jdk15on-1.70.jar:$LIBS/bcutil-jdk15on-1.70.jar

sed -e 's/<manifest /<manifest package="com.xp.nicoics" /' \
  "$ROOT/app/src/main/AndroidManifest.xml" > "$WORK/AndroidManifest.xml"

# aapt (v1), NOT aapt2: aapt2 emits UTF-8 string pools (flags 0x100) that
# Android 2.1's StringBlock misreads (IndexOutOfBoundsException during layout
# inflation, reproduced on an API 7 emulator 2026-12-01). aapt v1 emits the
# classic UTF-16 pools that old Android parses correctly.
"$BT/aapt" package -f -M "$WORK/AndroidManifest.xml" -S "$ROOT/app/src/main/res" \
  -A "$ROOT/app/src/main/assets" -I "$AJAR" \
  --version-code 27 --version-name 0.5.10-beta -J "$WORK/gen" -F "$WORK/base.apk"

find "$ROOT/app/src/main/java" "$WORK/gen" -name '*.java' > "$WORK/sources.txt"
"$JAVA_HOME/bin/javac" -source 7 -target 7 -encoding UTF-8 -cp "$AJAR:$BC_CP" -d "$WORK/classes" @"$WORK/sources.txt"

"$JAVA_HOME/bin/jar" cf "$WORK/app.jar" -C "$WORK/classes" .
# R8 shrink + dex in one step (replaces d8; --min-api 15 emits dex 035)
"$JAVA_HOME/bin/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 \
  --release --min-api 15 --lib "$AJAR" \
  --pg-conf "$ROOT/manual/r8-rules.txt" \
  --output "$WORK/dex" \
  "$WORK/app.jar" "$LIBS/bctls-jdk15on-1.70.jar" "$LIBS/bcprov-jdk15on-1.70.jar" "$LIBS/bcutil-jdk15on-1.70.jar"
ls -lh "$WORK/dex"

cp "$WORK/base.apk" "$WORK/unsigned.apk"
cd "$WORK/dex"; for d in *.dex; do zip -q "$WORK/unsigned.apk" "$d"; done; cd "$ROOT"
"$BT/zipalign" -p -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"
KEYSTORE=$HOME/.android/debug.keystore
OUT=$ROOT/NicoLegacy-0.5.10-beta.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android --out "$OUT" "$WORK/aligned.apk"
"$BT/apksigner" verify --print-certs "$OUT"
ls -lh "$OUT"
sha256sum "$OUT"
