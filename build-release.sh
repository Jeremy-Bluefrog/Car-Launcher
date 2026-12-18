#!/usr/bin/env bash
# Release 簽章：先跑 build.sh 產 debug APK，再以 release keystore 重簽
# 成 ~/workspace/car-launcher-release.apk（另檔，不取代 debug 版）。
# keystore 與密碼檔在 ~/workspace/tools/（權限 600），不進原始碼包、
# 不寫入文件。遺失 keystore 將無法覆蓋升級 release 版，務必備份。
# 注意：debug 與 release 簽章不同，換裝需先備份設定、移除舊版再安裝。
set -euo pipefail
cd "$(dirname "$0")"
SDK=~/workspace/tools/android-sdk
BT=$SDK/build-tools/34.0.0
export JAVA_HOME=~/workspace/tools/jdk
export PATH=$JAVA_HOME/bin:$PATH
KS=~/workspace/tools/release.keystore
PWFILE=~/workspace/tools/.release-keystore-password
[ -f "$KS" ] && [ -f "$PWFILE" ] || { echo "找不到 release keystore/密碼檔"; exit 1; }
./build.sh
PW=$(cat "$PWFILE")
WORK=$(mktemp -d /tmp/carrelease.XXXXXX)
trap 'rm -rf "$WORK"' EXIT
mkdir "$WORK/apk"
(cd "$WORK/apk" && unzip -q ~/workspace/car-launcher-debug.apk \
  && rm -f META-INF/*.SF META-INF/*.RSA META-INF/*.MF META-INF/*.EC \
  && zip -q -r -X "$WORK/base.apk" .)
$BT/zipalign -f 4 "$WORK/base.apk" "$WORK/aligned.apk"
$BT/zipalign -c 4 "$WORK/aligned.apk"
$BT/apksigner sign --ks "$KS" --ks-pass "pass:$PW" --key-pass "pass:$PW" \
  --ks-key-alias carlauncher --out "$WORK/release.apk" "$WORK/aligned.apk"
$BT/apksigner verify --verbose "$WORK/release.apk" | head -8
BADGING=$($BT/aapt dump badging "$WORK/release.apk")
echo "$BADGING" | head -3
grep -q "sdkVersion:'29'" <<<"$BADGING" || { echo "minSdk 不是 29"; exit 1; }
mv "$WORK/release.apk" ~/workspace/car-launcher-release.apk
ls -la ~/workspace/car-launcher-release.apk
echo "OK release"
