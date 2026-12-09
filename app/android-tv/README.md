# 红果短剧 · Android TV 壳

一个全屏 WebView，加载自家服务器（默认 `http://192.168.11.120:8788/ui`，Basic Auth）。
不依赖 Gradle/AndroidX，`build.sh` 用 aapt2 + ecj + d8 + apksigner 直接出 APK。

## 构建

```bash
bash app/android-tv/build.sh      # → app/android-tv/out/红果短剧-TV-v1.0.apk(日常装的包, 不开调试)
HG_TV_DEBUG=1 bash app/android-tv/build.sh   # 调试包: 开 WebView 远程调试, 排查电视问题时用
```

依赖（本机 `~/tools`）：`android-sdk`（build-tools 34.0.0 + platforms;android-34）、JRE 21、`ecj-3.33.0.jar`（缺则自动从 maven 镜像下载并校验 sha256）、macOS 自带 `sips`/`zip`。
签名用标准调试证书 `~/.android/debug.keystore`（别名 `androiddebugkey`/口令 `android`，自装用，不进仓库）。
默认包**不**带 `--debug-mode`（不是 debuggable，同电视上有 adb 的人也 `run-as` 不进它的数据）；`HG_TV_DEBUG=1` 构建的调试包才标 debuggable，WebView 远程调试只在这类包里开，壳里按 `FLAG_DEBUGGABLE` 判断。
`build/`、`out/` 是构建产物，不进仓库。

## 安装到电视

1. **adb**：电视开「开发者选项 → USB/网络调试」，`adb connect <电视IP>:5555 && adb install -r 红果短剧-TV-v1.0.apk`
2. **U 盘**：拷到 U 盘插电视，用电视自带文件管理器打开（需允许「未知来源安装」）

首次启动弹「服务器设置」：焦点在用户名框，填地址 / 用户名 / 密码，保存即进。
以后改：遥控器 **菜单键**（焦点直接落在「保存」，不乱弹键盘；↑ 依次到密码、用户名、地址）。
输入时软键盘开着，方向键归键盘（在屏幕键盘里上下选键）；**返回键**先收键盘，键盘收了以后 ↑↓ 才是在输入框间移动；软键盘的「下一项/完成」也能跳。

- 密码错了不会再死循环：服务器一回 401 就重新弹设置，标题写着「账号或密码不对(主机名)」
- 把地址改成**别的服务器**时，预填的账号密码会被清空，必须重输——旧密码不会跟着发给新主机
- 凭据只交给设置里的那台主机；页面里第三方图片/CDN 要登录的话一律拒绝

## 遥控器

- 方向键在海报/集数/选季/按钮间移动（橙色框为焦点），OK = 点击
- 详情打开后焦点落在「继续播放」或第一集；**↓** 从「继续播放」直接到「跳到第 N 集」输入框（输入集号 → OK；填了没有的集号会在上方提示）
- 「跳到第 N 集」输入框里：**↑** 回「继续播放」，**↓** 到集号区（数字键盘不锁焦点）
- 按集号/继续播放/下一集 起播后，焦点跟到画面：**OK = 暂停/继续，← / → = 快退 / 快进 10 秒，↓ = 工具栏（全屏、下一集、倍速、弹幕…）**
- **⛶ 全屏**（或双击画面）：画面铺满，左上角显示「剧名 · 第 N 集 / 总集数」；全屏里 OK/←/→ 同上，**↑** 到 ⤢ 可退出
- **返回键**逐级退：退出全屏 → 收起弹幕设置面板 → 关详情（焦点回到刚才那张海报）→ 退出 App
- 弹幕 ⚙ 面板：滑块上 ←/→ 调值，↑/↓ 在面板里上下移动，「关闭」按钮收起；屏幕上方放不下时面板自动往下弹
- 播放中屏幕不休眠，暂停/结束/关详情后恢复

## 与页面的约定

- 壳在 UA 后加 ` HGApp/1`，页面据此进入 App 模式：全屏 = 播放器容器铺满（`cssfs`），不走元素全屏
- 页面 `webkit.messageHandlers.hg.postMessage({cmd:'fs'})` → 壳注入的垫片 → `HGAndroid.fs()`
- 页面 `HGAndroid.keepScreenOn(bool)` → 播放中不休眠
- 返回键：壳调页面 `hgBack()`，返回 `true` 表示页面自己处理了一级，否则 App 退出
- 页面给可点的 div 补了 `tabindex`，Enter/空格 = 点击；详情打开/全屏时其余区域 `inert`，焦点跑不到遮罩后面
- debuggable 包开了 `setWebContentsDebuggingEnabled`：`adb forward tcp:9222 localabstract:webview_devtools_remote_<pid>` 后可用 CDP 调页面（App 退到后台时 devtools 不响应，要先拉回前台）

## 已知限制

- 原生 video 控件在电视上用遥控器只能 OK 暂停/继续和 ←/→ 快进快退，拖到任意位置不便（后续可做自定义控件）
- 没在真电视上验过，只在 Android 14 arm64 模拟器上全流程验过（设置→登录→榜单→详情→跳集→播放→全屏→返回；错密码重设；换地址清凭据；切后台再回来常亮恢复）
- 焦点隔离(`inert`)要系统 WebView ≥ Chrome 102；更老的电视上详情/全屏时方向键仍可能跑到被遮住的控件上
- 签名是调试证书：只适合家里侧载，不能上应用商店
- 不同电视的输入法可能仍吞方向键（模拟器上已针对联想输入法处理）
