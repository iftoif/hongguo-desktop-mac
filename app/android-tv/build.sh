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
export JAVA_HOME="$JRE" PATH="$JRE/bin:$PATH"   # d8 / apksigner 是 exec java 的脚本, 从 PATH 找 java
ECJ="$HOME/tools/ecj-3.33.0.jar"
ECJ_SHA="f7686c4960cf70c2ebc5c500a73a8cfc04541b730c18f1c5c21329889b137f45"   # 3.33.0 官方包的 sha256(下错了/镜像返回错误页就别拿来编译)
ICON="${ICON_PNG:-$REPO/../upstream/hongguo-tv/desktop/resources/appicon-macos.png}"
KS="$HOME/.android/debug.keystore"      # 标准调试签名(别名 androiddebugkey / 口令 android), 只用于自装, 不进仓库
VERSION="1.0"; VCODE="1"
OUT="$HERE/out"; BUILD="$HERE/build"
APPNAME="红果短剧"
if [ "${HG_TV_DEBUG:-}" = "1" ]; then DBG="--debug-mode"; SUF="-debug"; else DBG=""; SUF=""; fi   # 只有正好 =1 才出调试包(=0/空 都不出)

[ -x "$BT/aapt2" ] || { echo "缺 build-tools: $BT"; exit 1; }
[ -f "$AJAR" ] || { echo "缺 platforms;android-34: $AJAR"; exit 1; }
[ -x "$JRE/bin/java" ] || { echo "缺 JRE: $JRE"; exit 1; }
if [ -f "$ECJ" ] && ! echo "$ECJ_SHA  $ECJ" | shasum -a 256 -c - >/dev/null 2>&1; then echo "已有的 ecj 校验不过, 重新下载"; rm -f "$ECJ"; fi   # 下坏过一次的文件不能绕过校验
if [ ! -f "$ECJ" ]; then
  echo "下载 ecj(Java 编译器, ~3MB)..."; mkdir -p "$(dirname "$ECJ")"
  curl -fsSL -o "$ECJ.tmp" "https://maven.aliyun.com/repository/public/org/eclipse/jdt/ecj/3.33.0/ecj-3.33.0.jar"
  echo "$ECJ_SHA  $ECJ.tmp" | shasum -a 256 -c - >/dev/null || { echo "ecj 校验不过(镜像返回了别的东西?)"; rm -f "$ECJ.tmp"; exit 1; }
  mv "$ECJ.tmp" "$ECJ"
fi
[ -f "$ICON" ] || { echo "缺图标: $ICON"; exit 1; }
if [ ! -f "$KS" ]; then
  mkdir -p "$(dirname "$KS")"
  "$JRE/bin/keytool" -genkeypair -keystore "$KS" -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=Android,C=US"
fi

rm -rf "$BUILD"; mkdir -p "$OUT" "$BUILD/gen/res" "$BUILD/classes"
rm -f "$OUT/hongguo-tv-v$VERSION$SUF.apk" "$OUT/hongguo-tv-v$VERSION$SUF.apk.idsig" "$OUT/$APPNAME-TV-v$VERSION$SUF.apk"   # 只清掉这次要出的这个包(以前把整个 out/ 删光: 出调试包会顺手删掉上一次出的正式包, 以及自己放进 out/ 的别的文件)

# 1) 图标(从 macOS 图标切各密度) + 资源
for spec in mdpi:48 hdpi:72 xhdpi:96 xxhdpi:144 xxxhdpi:192; do
  d="${spec%%:*}"; s="${spec##*:}"; mkdir -p "$BUILD/gen/res/mipmap-$d"
  sips -z "$s" "$s" "$ICON" --out "$BUILD/gen/res/mipmap-$d/ic_launcher.png" >/dev/null
done
cp -R "$HERE/res/." "$BUILD/gen/res/"
# 0) 可选: 内置服务器账号。app/android-tv/local/hg-creds.txt(url=... user=... pass=... 各一行; 已在 .gitignore, 不进仓库)
#    → assets/hg_creds.txt。带了账号的 APK 里账号密码是明文, 只能自己家用、不能外发; 没有这个文件就是普通包(首次使用照旧手填)
mkdir -p "$BUILD/assets"
if [ -f "$HERE/local/hg-creds.txt" ]; then cp "$HERE/local/hg-creds.txt" "$BUILD/assets/hg_creds.txt"; CREDS_NOTE="内置了服务器账号"; else CREDS_NOTE="未内置账号"; fi
"$BT/aapt2" compile --dir "$BUILD/gen/res" -o "$BUILD/res.zip"
"$BT/aapt2" link -o "$BUILD/base.apk" -I "$AJAR" --manifest "$HERE/AndroidManifest.xml" \
  --min-sdk-version 21 --target-sdk-version 34 --version-code "$VCODE" --version-name "$VERSION" $DBG -A "$BUILD/assets" "$BUILD/res.zip"   # HG_TV_DEBUG=1 才标 debuggable(WebView 远程调试/run-as 才开); 默认包不开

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
  --out "$OUT/hongguo-tv-v$VERSION$SUF.apk" "$BUILD/aligned.apk"
"$BT/apksigner" verify "$OUT/hongguo-tv-v$VERSION$SUF.apk"
cp "$OUT/hongguo-tv-v$VERSION$SUF.apk" "$OUT/$APPNAME-TV-v$VERSION$SUF.apk"
"$BT/aapt2" dump badging "$OUT/hongguo-tv-v$VERSION$SUF.apk" | grep -E "^package|sdkVersion|targetSdkVersion|application-label:|launchable|leanback|uses-feature" | sed -n '1,8p'   # pipefail 下 head 提前关管道会让前面 SIGPIPE 报错
echo; echo "✅ $OUT/$APPNAME-TV-v$VERSION$SUF.apk ($(du -h "$OUT/hongguo-tv-v$VERSION$SUF.apk" | cut -f1))  [$CREDS_NOTE]"
