#!/usr/bin/env bash
# 构建 macOS 独立 App: app/mac/main.swift → <仓库根>/红果短剧.app(与 start.sh 同目录, App 据此找到本地服务栈)
# 依赖: Xcode / Command Line Tools 的 swiftc(swift 5 模式即可), 可选 ICON_PNG 生成图标。
# 用法: app/mac/build.sh [--install]     # --install 额外复制一份到 /Applications(或 ~/Applications)
# 产物签名: ad-hoc(codesign -s -), 本机构建无 quarantine, 可直接双击运行。
set -euo pipefail
HERE="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO="$(cd "$HERE/../.." && pwd)"
APP="$REPO/红果短剧.app"
NAME="Hongguo"
ICON_PNG="${ICON_PNG:-$REPO/../upstream/hongguo-tv/desktop/resources/appicon-macos.png}"

rm -rf "$APP"
mkdir -p "$APP/Contents/MacOS" "$APP/Contents/Resources"
cp "$HERE/Info.plist" "$APP/Contents/Info.plist"
echo "[app] swiftc …"
xcrun swiftc -O -swift-version 5 -framework AppKit -framework WebKit \
  -target "$(uname -m)-apple-macos12.3" \
  -o "$APP/Contents/MacOS/$NAME" "$HERE/main.swift"

# 图标: 有 PNG 就转 icns; 没有就用系统默认
if [ -f "$ICON_PNG" ]; then
  ICONSET="$(mktemp -d)/Icon.iconset"; mkdir -p "$ICONSET"
  for s in 16 32 64 128 256 512; do
    sips -z $s $s "$ICON_PNG" --out "$ICONSET/icon_${s}x${s}.png" >/dev/null
    d=$((s*2)); sips -z $d $d "$ICON_PNG" --out "$ICONSET/icon_${s}x${s}@2x.png" >/dev/null
  done
  iconutil -c icns "$ICONSET" -o "$APP/Contents/Resources/Icon.icns" && echo "[app] icon ok"
fi

echo "[app] codesign(ad-hoc) …"
codesign --force --deep -s - "$APP" >/dev/null 2>&1 || true
echo "[app] ✅ $APP"
echo "      双击打开; 菜单「红果短剧 → 服务器地址…」(⌘,): 留空=本机服务, 填 http://用户:密码@192.168.11.120:8788=直连服务器(Basic Auth 不弹框)"

if [ "${1:-}" = "--install" ]; then
  DEST="/Applications"; [ -w "$DEST" ] || DEST="$HOME/Applications"; mkdir -p "$DEST"
  rm -rf "$DEST/红果短剧.app"; cp -R "$APP" "$DEST/红果短剧.app"
  echo "[app] ✅ 已安装到 $DEST/红果短剧.app (本地服务栈仍从 $REPO 运行)"
fi
