#!/usr/bin/env bash
# 車機啟動器手動工具鏈建置：aapt2 -> javac -> d8 -> zipalign -> apksigner。
# 版本單一來源：app/build.gradle。全部驗證通過後才 mv 交付，失敗不覆寫舊版。
set -euo pipefail
cd "$(dirname "$0")"
SDK=${SDK:-$HOME/workspace/tools/android-sdk}
BT=$SDK/build-tools/34.0.0
AJ=$SDK/platforms/android-34/android.jar
if [ -d ~/workspace/tools/jdk ] && [ -z "${CI:-}" ]; then export JAVA_HOME=~/workspace/tools/jdk; export PATH=$JAVA_HOME/bin:$PATH; fi
VERSION_CODE=$(grep -o 'versionCode [0-9]*' app/build.gradle | grep -o '[0-9]*')
VERSION_NAME=$(grep -o "versionName '[^']*'" app/build.gradle | cut -d"'" -f2)
[ -n "$VERSION_CODE" ] && [ -n "$VERSION_NAME" ] || { echo "版本解析失敗"; exit 1; }
echo "building $VERSION_NAME (versionCode $VERSION_CODE)"
BUILD=$(mktemp -d /tmp/carbuild.XXXXXX)
trap 'rm -rf "$BUILD"' EXIT
mkdir -p "$BUILD/res" "$BUILD/classes" "$BUILD/dex"
$BT/aapt2 compile --dir app/src/main/res -o "$BUILD/res.zip"
$BT/aapt2 link -o "$BUILD/base.apk" -I $AJ --manifest app/src/main/AndroidManifest.xml \
  --java "$BUILD/gen" --min-sdk-version 29 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME" -A app/src/main/assets "$BUILD/res.zip"
find app/src/main/java "$BUILD/gen" -name "*.java" > "$BUILD/sources.txt"
javac -encoding UTF-8 -source 17 -target 17 -cp $AJ:app/libs/brouter-1.7.10-ro.jar -d "$BUILD/classes" @"$BUILD/sources.txt"
$BT/d8 --release --lib $AJ --min-api 29 --output "$BUILD/dex" $(find "$BUILD/classes" -name "*.class") app/libs/brouter-1.7.10-ro.jar
cp "$BUILD/base.apk" "$BUILD/unsigned.apk"
DEX_COUNT=0
for dex in "$BUILD"/dex/classes*.dex; do
  [ -f "$dex" ] || { echo "找不到 classes.dex"; exit 1; }
  cp "$dex" "$BUILD/$(basename "$dex")"
  (cd "$BUILD" && zip -q -9 unsigned.apk "$(basename "$dex")")
  DEX_COUNT=$((DEX_COUNT + 1))
done
[ "$DEX_COUNT" -ge 1 ] || { echo "dex 數量異常"; exit 1; }
mkdir -p "$BUILD/lib"
cp -r app/src/main/jniLibs/* "$BUILD/lib/"
(cd "$BUILD" && zip -q -9 -r unsigned.apk lib)
$BT/zipalign -f 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
$BT/zipalign -c 4 "$BUILD/aligned.apk"
$BT/apksigner sign --ks "${KEYSTORE:-$HOME/workspace/tools/debug.keystore}" --ks-pass pass:android \
  --key-pass pass:android --out "$BUILD/signed.apk" "$BUILD/aligned.apk"
BADGING=$($BT/aapt dump badging "$BUILD/signed.apk")
echo "$BADGING" | head -5
grep -q "package: name='com.kuo.carlauncher' versionCode='$VERSION_CODE' versionName='$VERSION_NAME'" <<<"$BADGING" || { echo "badging package/version 不符"; exit 1; }
grep -q "sdkVersion:'29'" <<<"$BADGING" || { echo "minSdk 不是 29"; exit 1; }
grep -q "targetSdkVersion:'34'" <<<"$BADGING" || { echo "targetSdk 不是 34"; exit 1; }
grep -q "native-code: 'arm64-v8a' 'armeabi-v7a'" <<<"$BADGING" || { echo "native-code 不符"; exit 1; }
$BT/apksigner verify --verbose "$BUILD/signed.apk" | head -8
LISTING=$(unzip -l "$BUILD/signed.apk")
grep -qE ' classes\.dex$' <<<"$LISTING" || { echo "classes.dex 不在 APK 根目錄"; exit 1; }
if grep -qE ' dex/classes' <<<"$LISTING"; then echo "dex 誤放子目錄"; exit 1; fi
grep -q " assets/profiles2/car-fast.brf$" <<<"$LISTING" || { echo "缺少算路 profile"; exit 1; }
for so in lib/arm64-v8a/libcarwhisper.so lib/arm64-v8a/libcarllm.so lib/arm64-v8a/libllama.so lib/armeabi-v7a/libcarwhisper.so; do
  grep -q " $so\$" <<<"$LISTING" || { echo "缺少 $so"; exit 1; }
done
APK_OUT=${APK_OUT:-$HOME/workspace/car-launcher-debug.apk}
mv "$BUILD/signed.apk" "$APK_OUT"
ls -la "$APK_OUT"
echo "OK $VERSION_NAME ($VERSION_CODE)"
