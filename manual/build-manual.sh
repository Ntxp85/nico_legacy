#!/bin/bash
# Manual APK build for Android 4.0.4 (API 15) - NicoICS v0.2 standalone.
# App code + BouncyCastle TLS (pure Java) shrunk by R8 to a single dex 035.
set -e
export JAVA_HOME=${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}
export PATH="$JAVA_HOME/bin:$PATH"
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
BT=$SDK/build-tools/34.0.0
AJAR=$SDK/platforms/android-34/android.jar
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$ROOT/manual/work
LIBS=$ROOT/manual/libs
rm -rf "$WORK"; mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex"
BC_CP=$LIBS/bctls-jdk15on-1.70.jar:$LIBS/bcprov-jdk15on-1.70.jar:$LIBS/bcutil-jdk15on-1.70.jar

sed -e 's/<manifest /<manifest package="com.xp.nicoics" /' \
  "$ROOT/app/src/main/AndroidManifest.xml" > "$WORK/AndroidManifest.xml"

"$BT/aapt2" compile --dir "$ROOT/app/src/main/res" -o "$WORK/res.zip"
"$BT/aapt2" link -o "$WORK/base.apk" -I "$AJAR" \
  --manifest "$WORK/AndroidManifest.xml" "$WORK/res.zip" \
  -A "$ROOT/app/src/main/assets" \
  --min-sdk-version 3 --target-sdk-version 15 \
  --version-code 17 --version-name 0.5-beta --java "$WORK/gen"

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
OUT=$ROOT/NicoLegacy-0.5-beta.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android --out "$OUT" "$WORK/aligned.apk"
"$BT/apksigner" verify --print-certs "$OUT"
ls -lh "$OUT"
sha256sum "$OUT"
