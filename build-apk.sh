#!/bin/bash
# 미스킴 호출어 수동 빌드 (Gradle 없이 aapt2 + kotlinc + javac + d8). GatePass 방식 계승.
# v0.2.0: 엔진이 Vosk라 vosk+jna AAR(libs-aar/)의 클래스·네이티브 .so를 병합하고,
# 한국어 소형 모델(downloads/model/vosk-model-small-ko-0.22)을 assets/model-ko 로 넣는다.
#
# 준비물:
#   JAVA_HOME    JDK 17 (기본: /usr/lib/jvm/java-17-openjdk-amd64)
#   ANDROID_SDK  build-tools/34.0.0 + android-34 (기본: ~/workspace/eptw-gas-app/android-sdk)
#   KOTLINC_HOME kotlinc (기본: ~/workspace/eptw-gas-app/tools/kotlinc)
# 버전은 gradle.properties 의 wakeword.versionCode / wakeword.versionName.
set -e
cd "$(dirname "$0")"

export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}"
export PATH="$JAVA_HOME/bin:$PATH"
SDK="${ANDROID_SDK:-$HOME/workspace/eptw-gas-app/android-sdk}"
KOTLINC_HOME="${KOTLINC_HOME:-$HOME/workspace/eptw-gas-app/tools/kotlinc}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/android-34/android.jar"
KOTLINC="$KOTLINC_HOME/bin/kotlinc"
STDLIB="$KOTLINC_HOME/lib/kotlin-stdlib.jar"
# build-tools 34의 d8(R8 8.2.2-dev)은 JNA의 CallbackReference$DefaultCallbackProxy에서 NPE로 죽는다.
# 캠성 빌드용으로 받아둔 단독 R8 8.7.18의 D8을 쓴다 (2026-11-20 실측으로 우회 확인).
R8_JAR="${R8_JAR:-$HOME/workspace/camsung-build/tools/r8.jar}"
OUT="$PWD/build-manual"
VOSK_AAR="$PWD/libs-aar/vosk-android-0.3.75.aar"
JNA_AAR="$PWD/libs-aar/jna-5.18.1.aar"
VOSKX="$OUT/vosk-aar"
JNAX="$OUT/jna-aar"
MODEL_SRC="$PWD/downloads/model/vosk-model-small-ko-0.22"

VERSION_CODE=$(grep '^wakeword.versionCode=' gradle.properties | cut -d= -f2)
VERSION_NAME=$(grep '^wakeword.versionName=' gradle.properties | cut -d= -f2)
APK="$PWD/misskim-wakeword-$VERSION_NAME.apk"

for need in "$JAVA_HOME/bin/java" "$BT/aapt2" "$BT/zipalign" "$BT/apksigner" "$PLATFORM" "$KOTLINC" "$STDLIB" "$R8_JAR" "$VOSK_AAR" "$JNA_AAR" "$MODEL_SRC/am/final.mdl"; do
  if [ ! -e "$need" ]; then
    echo "준비물이 없습니다: $need" >&2
    exit 1
  fi
done

rm -rf "$OUT"
mkdir -p "$OUT/gen" "$OUT/classes" "$OUT/res-zips" "$VOSKX" "$JNAX"
unzip -o -q "$VOSK_AAR" -d "$VOSKX"
unzip -o -q "$JNA_AAR" -d "$JNAX"

echo "== 1. aapt2 compile (앱 리소스만 — vosk/jna AAR에는 병합할 리소스가 없다) =="
"$BT/aapt2" compile --dir app/src/main/res -o "$OUT/res-zips/app.zip"

echo "== 2. aapt2 link (R.java + APK 골격, 버전 $VERSION_NAME / $VERSION_CODE) =="
"$BT/aapt2" link -o "$OUT/app.unaligned.apk" \
  -I "$PLATFORM" \
  --manifest app/src/main/AndroidManifest.xml \
  --version-code "$VERSION_CODE" \
  --version-name "$VERSION_NAME" \
  --min-sdk-version 31 \
  --target-sdk-version 34 \
  --java "$OUT/gen" \
  --auto-add-overlay \
  "$OUT/res-zips/app.zip"

echo "== 3. kotlinc compile =="
find app/src/main/java -name '*.kt' > "$OUT/sources.txt"
find "$OUT/gen" -name '*.java' >> "$OUT/sources.txt"
"$KOTLINC" -cp "$PLATFORM:$VOSKX/classes.jar:$JNAX/classes.jar" -d "$OUT/classes" @"$OUT/sources.txt"

echo "== 3.5. javac (생성된 R 클래스 — kotlinc는 .java를 바이트코드로 안 바꾼다) =="
find "$OUT/gen" -name '*.java' > "$OUT/r-sources.txt"
"$JAVA_HOME/bin/javac" -cp "$PLATFORM" -d "$OUT/classes" @"$OUT/r-sources.txt"

echo "== 4. d8 dex (앱 + vosk + jna + kotlin-stdlib, R8 8.7.18 단독 jar) =="
(cd "$OUT/classes" && "$JAVA_HOME/bin/jar" cf "$OUT/classes.jar" .)
"$JAVA_HOME/bin/java" -cp "$R8_JAR" com.android.tools.r8.D8 \
  --lib "$PLATFORM" --release --min-api 31 \
  --output "$OUT" \
  "$OUT/classes.jar" "$VOSKX/classes.jar" "$JNAX/classes.jar" "$STDLIB"

echo "== 5. APK에 classes.dex + 네이티브 .so + 모델 assets 넣기 =="
cp "$OUT/app.unaligned.apk" "$OUT/app.apk"
mkdir -p "$OUT/lib/arm64-v8a"
cp "$VOSKX/jni/arm64-v8a/libvosk.so" "$OUT/lib/arm64-v8a/"
cp "$JNAX/jni/arm64-v8a/libjnidispatch.so" "$OUT/lib/arm64-v8a/"
mkdir -p "$OUT/stage/assets/model-ko"
cp -r "$MODEL_SRC/." "$OUT/stage/assets/model-ko/"
(cd "$OUT" && zip -q app.apk classes*.dex && zip -q app.apk lib/arm64-v8a/libvosk.so lib/arm64-v8a/libjnidispatch.so)
(cd "$OUT/stage" && zip -q -1 -r "$OUT/app.apk" assets)

echo "== 6. zipalign + 서명 =="
KEYSTORE="$PWD/misskim-wakeword.keystore"
if [ ! -f "$KEYSTORE" ]; then
  # v0.2.3: 새 키를 조용히 만들면 기존 설치와 서명이 달라져 업데이트가 깨진다 — 실패시키고 백업에서 복원하게 한다.
  echo "키스토어가 없습니다: $KEYSTORE — 백업에서 복원한 뒤 다시 빌드하세요 (새 키 생성 금지)" >&2
  exit 1
fi
# -p: .so 페이지 정렬 (build-tools 34 문법). libvosk/libjnidispatch 모두 ELF 정렬 0x4000(16KB) 확인됨.
"$BT/zipalign" -f -p 4 "$OUT/app.apk" "$OUT/app-aligned.apk"
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass pass:android \
  --key-pass pass:android --out "$APK" "$OUT/app-aligned.apk"
"$BT/apksigner" verify "$APK"
# 산출물 검증 (v0.2.3): 필수 구성요소가 빠지면 런타임에야 드러나므로 여기서 실패시킨다.
for entry in classes.dex lib/arm64-v8a/libvosk.so lib/arm64-v8a/libjnidispatch.so assets/model-ko/am/final.mdl assets/model-ko/graph/Gr.fst; do
  unzip -l "$APK" | grep -q " $entry\$" || { echo "APK에 필수 항목이 없습니다: $entry" >&2; exit 1; }
done
ls -lh "$APK"
echo "BUILD OK: $APK"
