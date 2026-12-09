# 红果短剧 · Android TV 壳

一个全屏 WebView，加载自家服务器（默认 `http://192.168.11.120:8788/ui`，Basic Auth）。
不依赖 Gradle/AndroidX，`build.sh` 用 aapt2 + ecj + d8 + apksigner 直接出 APK。

## 构建

```bash
bash app/android-tv/build.sh      # → app/android-tv/out/红果短剧-TV-v1.0.apk
```

依赖（本机 `~/tools`）：`android-sdk`（build-tools 34.0.0 + platforms;android-34）、JRE 21、`ecj-3.33.0.jar`（缺则自动从 maven 镜像下载）、macOS 自带 `sips`/`zip`。
签名用标准调试证书 `~/.android/debug.keystore`（别名 `androiddebugkey`/口令 `android`，自装用，不进仓库）。

## 安装到电视

1. **adb**：电视开「开发者选项 → USB/网络调试」，`adb connect <电视IP>:5555 && adb install -r 红果短剧-TV-v1.0.apk`
2. **U 盘**：拷到 U 盘插电视，用电视自带文件管理器打开（需允许「未知来源安装」）

首次启动弹「服务器设置」：填地址 / 用户名 / 密码（遥控器 ↑↓ 在输入框间移动，软键盘的「下一项/完成」也能跳），保存即进。
以后改：遥控器 **菜单键**。

## 遥控器

- 方向键在海报/集数/选季/按钮间移动（橙色框为焦点），OK = 点击
- 播放页：**⛶ 全屏** 或双击画面；**返回键**：退出全屏 → 关详情 → 退出 App
- 播放中屏幕不休眠

## 与页面的约定

- 壳在 UA 后加 ` HGApp/1`，页面据此进入 App 模式：全屏 = 播放器容器铺满（`cssfs`），不走元素全屏
- 页面 `webkit.messageHandlers.hg.postMessage({cmd:'fs'})` → 壳注入的垫片 → `HGAndroid.fs()`
- 页面 `HGAndroid.keepScreenOn(bool)` → 播放中不休眠
- 页面给可点的 div 补了 `tabindex`，Enter/空格 = 点击
- 壳开了 `setWebContentsDebuggingEnabled(true)`：`adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>` 后可用 CDP 调页面

## 已知限制

- 原生 video 控件在电视上用遥控器只能 OK 暂停/继续，拖进度不便（后续可做自定义控件）
- 没在真电视上验过，只在 Android 14 arm64 模拟器上全流程验过（设置→登录→榜单→详情→播放→全屏→返回）
