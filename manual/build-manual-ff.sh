#!/bin/bash
# Experimental FFmpeg software-decoder build of nico legacy.
# Same as build-manual.sh (aapt v1, R8, dex 035, same debug key) plus:
#  - libffplayer.so (JNI, manual/jni/ffplayer.c) linked against the
#    minimal LGPL FFmpeg 3.4.8 in ~/workspace/nico-legacy-ff/build/<abi>
#  - native libs packaged under lib/<abi>/ for armeabi-v7a and armeabi
# Version is bumped so it installs over beta 0.5.10.
set -e
export JAVA_HOME=${JAVA_HOME:-$HOME/workspace/tools/jdk}
export PATH="$JAVA_HOME/bin:$PATH"
SDK=${ANDROID_HOME:-$HOME/workspace/tools/android-sdk}
BT=$SDK/build-tools/34.0.0
AJAR=$SDK/platforms/android-34/android.jar
ROOT=$(cd "$(dirname "$0")/.." && pwd)
WORK=$ROOT/manual/work-ff
LIBS=$ROOT/manual/libs
FFBASE=$HOME/workspace/nico-legacy-ff
NDK=$HOME/workspace/kinako-browser/phase2/build/android-ndk-r10e
TC=$NDK/toolchains/arm-linux-androideabi-4.9/prebuilt/linux-x86_64/bin/arm-linux-androideabi
TCX=$NDK/toolchains/x86-4.9/prebuilt/linux-x86_64/bin/i686-linux-android
SYSROOT=$NDK/platforms/android-9/arch-arm
SYSROOTX=$NDK/platforms/android-9/arch-x86
rm -rf "$WORK"; mkdir -p "$WORK/gen" "$WORK/classes" "$WORK/dex"
BC_CP=$LIBS/bctls-jdk15on-1.70.jar:$LIBS/bcprov-jdk15on-1.70.jar:$LIBS/bcutil-jdk15on-1.70.jar

# --- native: build libffplayer.so per ABI ---
# FFmpeg install roots differ: ARM builds landed in out/<abi>, x86 in build/x86.
for ABI in armeabi-v7a armeabi x86; do
  mkdir -p "$WORK/lib/$ABI"
  case "$ABI" in
    armeabi-v7a)
      FFROOT=$FFBASE/out/armeabi-v7a; CC="$TC-gcc"; SR="$SYSROOT"
      ARCHFLAGS="-march=armv7-a -mfloat-abi=softfp -mfpu=vfpv3-d16" ;;
    armeabi)
      FFROOT=$FFBASE/out/armeabi; CC="$TC-gcc"; SR="$SYSROOT"
      ARCHFLAGS="-march=armv5te -msoft-float" ;;
    x86)
      FFROOT=$FFBASE/build/x86; CC="$TCX-gcc"; SR="$SYSROOTX"
      ARCHFLAGS="-march=i686" ;;
  esac
  "$CC" -shared -fPIC -O2 $ARCHFLAGS \
    --sysroot="$SR" \
    -I"$FFROOT/include" \
    "$ROOT/manual/jni/ffplayer.c" \
    -o "$WORK/lib/$ABI/libffplayer.so" \
    -L"$FFROOT/lib" -lavformat -lavcodec -lswscale -lswresample -lavutil \
    -lm -ldl -llog
  # only the 5 libs the player needs; libavfilter/libavdevice stay out
  cp "$FFROOT/lib"/libavformat.so "$FFROOT/lib"/libavcodec.so \
     "$FFROOT/lib"/libavutil.so "$FFROOT/lib"/libswscale.so \
     "$FFROOT/lib"/libswresample.so "$WORK/lib/$ABI/"
done

sed -e 's/<manifest /<manifest package="com.xp.nicoics" /' \
  "$ROOT/app/src/main/AndroidManifest.xml" > "$WORK/AndroidManifest.xml"

# aapt (v1), NOT aapt2: see build-manual.sh for the Android 2.1 string-pool reason.
"$BT/aapt" package -f -M "$WORK/AndroidManifest.xml" -S "$ROOT/app/src/main/res" \
  -A "$ROOT/app/src/main/assets" -I "$AJAR" \
  --version-code 41 --version-name 0.5.24-beta-ff -J "$WORK/gen" -F "$WORK/base.apk"

find "$ROOT/app/src/main/java" "$WORK/gen" -name '*.java' > "$WORK/sources.txt"
"$JAVA_HOME/bin/javac" -source 7 -target 7 -encoding UTF-8 -cp "$AJAR:$BC_CP" -d "$WORK/classes" @"$WORK/sources.txt"

"$JAVA_HOME/bin/jar" cf "$WORK/app.jar" -C "$WORK/classes" .
"$JAVA_HOME/bin/java" -cp "$BT/lib/d8.jar" com.android.tools.r8.R8 \
  --release --min-api 15 --lib "$AJAR" \
  --pg-conf "$ROOT/manual/r8-rules.txt" \
  --output "$WORK/dex" \
  "$WORK/app.jar" "$LIBS/bctls-jdk15on-1.70.jar" "$LIBS/bcprov-jdk15on-1.70.jar" "$LIBS/bcutil-jdk15on-1.70.jar"
ls -lh "$WORK/dex"

cp "$WORK/base.apk" "$WORK/unsigned.apk"
cd "$WORK/dex"; for d in *.dex; do zip -q "$WORK/unsigned.apk" "$d"; done; cd "$ROOT"
cd "$WORK"; zip -q -r "$WORK/unsigned.apk" lib; cd "$ROOT"
"$BT/zipalign" -p -f 4 "$WORK/unsigned.apk" "$WORK/aligned.apk"
KEYSTORE=$HOME/.android/debug.keystore
OUT=$ROOT/NicoLegacy-0.5.24-beta-ff.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android --key-pass pass:android --out "$OUT" "$WORK/aligned.apk"
"$BT/apksigner" verify --print-certs "$OUT"
ls -lh "$OUT"
sha256sum "$OUT"
