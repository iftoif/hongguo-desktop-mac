#!/bin/bash
# 红果短剧 · Android TV 壳 APK 构建(不依赖 Gradle/AndroidX): aapt2 + ecj + d8 + apksigner
# 用法: bash app/android-tv/build.sh            → app/android-tv/out/hongguo-tv-v1.0.apk
# 依赖(本机 ~/tools): android-sdk(build-tools 34.0.0 + platforms;android-34)、JRE 21、ecj.jar(缺则从 maven 镜像下载)、macOS 自带 sips/zip
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
SDK="${ANDROID_SDK_ROOT:-$HOME/tools/android-sdk}"
BT="$SDK/build-tools/34.0.0"
AJAR="$SDK/platforms/android-34/android.jar"
JRE="${JAVA_HOME:-$HOME/tools/jdk-21.0.13+9-jre/Contents/Home}"
ECJ="$HOME/tools/ecj-3.33.0.jar"
ICON="${ICON_PNG:-$REPO/../upstream/hongguo-tv/desktop/resources/appicon-macos.png}"
KS="$HOME/.android/debug.keystore"      # 标准调试签名(别名 androiddebugkey / 口令 android), 只用于自装, 不进仓库
VERSION="1.0"; VCODE="1"
OUT="$HERE/out"; BUILD="$HERE/build"
APPNAME="红果短剧"

[ -x "$BT/aapt2" ] || { echo "缺 build-tools: $BT"; exit 1; }
[ -f "$AJAR" ] || { echo "缺 platforms;android-34: $AJAR"; exit 1; }
[ -x "$JRE/bin/java" ] || { echo "缺 JRE: $JRE"; exit 1; }
[ -f "$ECJ" ] || { echo "下载 ecj(Java 编译器, ~3MB)..."; curl -sSL -o "$ECJ" "https://maven.aliyun.com/repository/public/org/eclipse/jdt/ecj/3.33.0/ecj-3.33.0.jar"; }
[ -f "$ICON" ] || { echo "缺图标: $ICON"; exit 1; }
if [ ! -f "$KS" ]; then
  "$JRE/bin/keytool" -genkeypair -keystore "$KS" -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
fi

rm -rf "$BUILD" "$OUT"; mkdir -p "$OUT" "$BUILD/gen/res" "$BUILD/classes"

# 1) 图标(从 macOS 图标切各密度) + 资源
for spec in mdpi:48 hdpi:72 xhdpi:96 xxhdpi:144 xxxhdpi:192; do
  d="${spec%%:*}"; s="${spec##*:}"; mkdir -p "$BUILD/gen/res/mipmap-$d"
  sips -z "$s" "$s" "$ICON" --out "$BUILD/gen/res/mipmap-$d/ic_launcher.png" >/dev/null
done
cp -R "$HERE/res/." "$BUILD/gen/res/"
"$BT/aapt2" compile --dir "$BUILD/gen/res" -o "$BUILD/res.zip"
"$BT/aapt2" link -o "$BUILD/base.apk" -I "$AJAR" --manifest "$HERE/AndroidManifest.xml" \
  --min-sdk-version 21 --target-sdk-version 34 --version-code "$VCODE" --version-name "$VERSION" "$BUILD/res.zip"

# 2) Java → class(ecj, 不需要 JDK) → dex(d8, 直接写进 apk)
# ecj 只有 compliance ≤ 8 才接受 -bootclasspath(把 android.jar 当系统类)
"$JRE/bin/java" -jar "$ECJ" -source 8 -target 8 -encoding UTF-8 -nowarn -proc:none \
  -bootclasspath "$AJAR" -d "$BUILD/classes" "$HERE"/src/com/hongguo/tv/*.java
mkdir -p "$BUILD/dex"   # d8 只接受目录或 .zip/.jar 当输出, 不认 .apk → 先出目录再塞进 apk
"$BT/d8" --release --min-api 21 --lib "$AJAR" --output "$BUILD/dex" "$BUILD"/classes/com/hongguo/tv/*.class
(cd "$BUILD/dex" && zip -q -j "$BUILD/base.apk" classes.dex)

# 3) 对齐 + 签名 + 校验
"$BT/zipalign" -f -p 4 "$BUILD/base.apk" "$BUILD/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --ks-key-alias androiddebugkey --key-pass pass:android \
  --out "$OUT/hongguo-tv-v$VERSION.apk" "$BUILD/aligned.apk"
"$BT/apksigner" verify "$OUT/hongguo-tv-v$VERSION.apk"
cp "$OUT/hongguo-tv-v$VERSION.apk" "$OUT/$APPNAME-TV-v$VERSION.apk"
"$BT/aapt2" dump badging "$OUT/hongguo-tv-v$VERSION.apk" | grep -E "^package|sdkVersion|targetSdkVersion|application-label:|launchable|leanback|uses-feature" | head -8
echo; echo "✅ $OUT/$APPNAME-TV-v$VERSION.apk ($(du -h "$OUT/hongguo-tv-v$VERSION.apk" | cut -f1))"
