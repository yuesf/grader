#!/bin/bash
set -e
SDK=/opt/android-sdk
BT=$SDK/build-tools/34.0.0
PLATFORM=$SDK/platforms/android-34/android.jar
cd "$(dirname "$0")"
ROOT=$(pwd)

# 版本号：改这里即可（AndroidManifest.xml 的 versionCode/versionName 若与参数不符，以本参数为准）
VERSION_CODE=24
VERSION_NAME=0.8.0
OUT="拍照阅卷-v${VERSION_NAME}.apk"

# 固定签名：必须留在 build/ 之外，否则每次 rm -rf build 都会换证书，导致无法覆盖安装
KEYSTORE="$ROOT/keys/grader.jks"
KS_PASS=grader2026
KS_ALIAS=grader

rm -rf build && mkdir -p build/gen build/obj build/dex

echo "[1/6] aapt2 compile"
$BT/aapt2 compile --dir res -o build/res.zip

echo "[2/6] aapt2 link"
$BT/aapt2 link -o build/base.apk \
  -I "$PLATFORM" \
  --manifest AndroidManifest.xml \
  -R build/res.zip --auto-add-overlay \
  --java build/gen \
  --min-sdk-version 24 --target-sdk-version 34 \
  --version-code "$VERSION_CODE" --version-name "$VERSION_NAME"

echo "[3/6] javac"
javac -encoding UTF-8 --release 11 -nowarn \
  -classpath "$PLATFORM" \
  -d build/obj \
  java/com/yuesf/grader/Store.java \
  java/com/yuesf/grader/Model.java \
  java/com/yuesf/grader/Bands.java \
  java/com/yuesf/grader/DeviceModel.java \
  java/com/yuesf/grader/AccountAuth.java \
  java/com/yuesf/grader/Handshake.java \
  java/com/yuesf/grader/AuthProbe.java \
  java/com/yuesf/grader/CapabilityProbe.java \
  java/com/yuesf/grader/Overlay.java \
  java/com/yuesf/grader/Diag.java \
  java/com/yuesf/grader/RecognizeCheck.java \
  java/com/yuesf/grader/Grade.java \
  java/com/yuesf/grader/GradeJob.java \
  java/com/yuesf/grader/ResultCache.java \
  java/com/yuesf/grader/Grader.java \
  java/com/yuesf/grader/GradeService.java \
  java/com/yuesf/grader/MainActivity.java \
  build/gen/com/yuesf/grader/R.java

echo "[4/6] d8"
$BT/d8 --lib "$PLATFORM" --min-api 24 --output build/dex $(find build/obj -name '*.class')

echo "[5/6] package"
cp build/base.apk build/unsigned.apk
cd build/dex && zip -q ../unsigned.apk classes.dex && cd "$ROOT/build"
$BT/zipalign -f 4 unsigned.apk aligned.apk

echo "[6/6] sign（固定 keystore）"
if [ ! -f "$KEYSTORE" ]; then
  echo "!! 未找到 $KEYSTORE，将生成一个新的自签名密钥。"
  echo "!! 新签名无法覆盖安装旧版本，必须先卸载；正式发布请使用你自己的签名并离线备份。"
  mkdir -p "$(dirname "$KEYSTORE")"
  keytool -genkeypair -v -keystore "$KEYSTORE" -storepass "$KS_PASS" -keypass "$KS_PASS" \
    -alias "$KS_ALIAS" -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=Amoo Grader, OU=Dev, O=Amoo, L=Shanghai, ST=Shanghai, C=CN" >/dev/null 2>&1
fi
$BT/apksigner sign --ks "$KEYSTORE" --ks-pass pass:$KS_PASS --ks-key-alias $KS_ALIAS \
  --key-pass pass:$KS_PASS --out "aligned-signed.apk" aligned.apk
$BT/apksigner verify --print-certs "aligned-signed.apk" | head -4

cp "aligned-signed.apk" "$ROOT/$OUT"
echo "产物：$ROOT/$OUT"
ls -lh "$ROOT/$OUT"
