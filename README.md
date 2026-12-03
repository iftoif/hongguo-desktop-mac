# 红果桌面版 · macOS 分支（Go 核心引擎）

红果短剧的自托管播放/下载部署：FastAPI 后端 + 浏览器 UI（`http://127.0.0.1:8787/ui`），同一套代码可跑在 macOS / Linux 服务器。

**2026-12 起默认引擎切换为 [aston314/hongguo-tv](https://github.com/aston314/hongguo-tv) 的 Go 核心**（`core/cmd/hongguotv`，本地构建为 `bin/hongguotv-core`）。旧的 unidbg 签名链（`dddmiku`/`waligora` 生态，需 JDK17）保留为 `--engine unidbg` 回退——其上游仓库已删库，签名 jar 不会再有更新。

| 组件 | 作用 |
|---|---|
| `bin/hongguotv-core` | Go 核心：设备注册、playback-v5 签名（纯 Go + goja）、CENC 解密、Range 媒体服务、账号（短信/扫码）、云端历史/收藏/进度同步、弹幕/评论/榜单/上新日历。监听 `127.0.0.1:8797`。 |
| `backend/engine_go.py` | 本地维护的适配器：把核心的 `/api/v1/*` 翻成 `hongguo.py` 的函数面（search/rank/latest/get_episodes/get_video_urls/manager…），其它模块零改动。 |
| `backend/desktop_account_go.py` | 账号同步路由（与旧 `desktop_account_api.py` 同路径同形状），登录/同步交给核心。 |
| `backend/server.py` | FastAPI：`/search` `/rank` `/latest` `/episodes` `/play` `/stream` `/download` + 新增 `/engine` `/danmaku` `/comments` `/related` `/rank/boards`。 |
| `backend/web/index.html` | Web UI：搜索/榜单(6 个榜)/今日上新/播放器(弹幕叠加、清晰度、连播预热)/评论/相关推荐/收藏/账号登录(含上行短信 MFA 提示)/下载。 |
| `start.sh` → `start_mac.py` | 启动器：拉起核心(或复用已运行的) + uvicorn；`--engine unidbg` 走旧链。 |

已在本机（Apple Silicon, macOS 27, arm64）端到端实测：搜索 → 榜单 → 详情 → 1080P 播放（Range 拖动、HEAD、206）→ 弹幕/评论/相关推荐 → 下载 MP4 → 本地收藏/进度，全部通过（`scripts/smoke.sh` 23/23）。未登录即可看；登录后进度/收藏同步到手机红果账号。

## 快速开始

前置：Python 3.11+（`uv` 或 pip）。Go 引擎**不需要 Java**；首次构建核心需要 Go 1.25+（`~/tools/go` 或 PATH 里的 `go`），或把别处构建好的 `hongguotv-core` 放到 `bin/`。

```bash
./start.sh                      # 首次: 建 venv → 构建/定位核心 → 起核心+API → 开浏览器
./start.sh 9000                 # 指定端口
./start.sh --engine unidbg      # 旧签名链回退(需 JDK17+)
scripts/smoke.sh                # 冒烟测试(对运行中的服务打全部接口)
scripts/build-core.sh --linux   # 只重建核心; --linux 额外产出服务器用的 linux/amd64 版本
```

打开 `http://127.0.0.1:8787/ui` 即可用——本机回环客户端免 api_key（服务只绑 127.0.0.1；限流保留，非回环来源仍要求 key）。若 UI 的 api_key 框留有旧值请清空。

### 独立 App（macOS）

`app/mac/build.sh` 用 `swiftc` 把 `app/mac/main.swift` 编成原生 `红果短剧.app`（WKWebView 壳，放在仓库根目录，与 `start.sh` 同目录）。双击即开：

- 本机服务没起时自动 `./start.sh 8787 --no-browser` 拉起（子进程，退出 App 时回收）；已起则直接加载。
- `WKPreferences.isElementFullscreenEnabled = true`（默认 NO）—— 播放器的「全屏」按钮 / 双击画面走 Fullscreen API，弹幕一起全屏。
- 「⬇️ 另存为」走 WKDownload 存到 `~/Downloads`；外站链接丢给默认浏览器。
- 菜单「红果短剧 → 服务器地址…」(⌘,) 填 `http://192.168.11.120:8788` → 直连服务器（不拉本地服务）；写成 `http://用户:密码@192.168.11.120:8788` 则 Basic Auth 不再弹框（凭据存在本机 defaults 里，加载时自动剥掉 userinfo）。留空 = 回到本机服务模式。
- `--install` 额外复制到 `/Applications`（本地服务栈仍从本仓库运行；可用 `HONGGUO_HOME` 环境变量改仓库路径）。

```bash
app/mac/build.sh            # 产物: <仓库>/红果短剧.app
app/mac/build.sh --install  # 另装一份到 /Applications
```

### 服务器（Linux, systemd）与局域网访问

```bash
deploy/deploy-server.sh --yes        # rsync 代码 + linux/amd64 核心 + venv + 两个 systemd 单元(hongguo-core / hongguo-web)
```

对外暴露用 `deploy/openresty-snippet.conf`（1Panel 的 OpenResty，conf.d 宿主路径 `/opt/1panel/www/conf.d/`）：独立 `server` 监听 8788，只放行家庭网段 + Basic Auth。**必须在代理层加鉴权**：后端只对回环来源免 api_key，经反代进来的请求对后端就是回环。不要把 8788 映射到公网。

### 清晰度 / 直链口径（重要）

- **Go 引擎没有 CDN 密文直链**：`/play` 返回的 `url`/`stream_url` 都是本服务的 `/stream?series_id=&vid=&quality=`——服务端让核心解析+解密后串流，`<video>` 直接可播，粘到 IDM/迅雷 是可播 MP4。服务停了链接就失效。
- `/stream` 支持 `Range`/`If-Range`/HEAD，回 206 + `Content-Range`；首播需核心下载整集（1080P 约 20MB，本机实测 1~2s，视 CDN 而定），之后的拖动/重放走核心缓存。
- 清晰度：`360P/480P/540P/720P/1080P`（UI 可选，默认 1080P）。

### 账号

账号页用手机号+验证码登录（走核心的 passport 链）。风控要求「上行短信验证」时，UI 会显示核心给的收件号码/内容/二维码，按提示用本机发一条短信后点「完成验证」。登录后观看进度/收藏写入核心本地库并同步云端（手机 App 可见）；未登录时进度/收藏只存本地。

## 目录

```
start.sh                      # 入口(zsh)
start_mac.py                  # 启动器: 定位/构建/复用核心, 起 uvicorn, 退出时收尾
scripts/build-core.sh         # 构建 hongguotv-core(固定上游 commit; --linux 交叉编译)
scripts/smoke.sh              # 冒烟测试
app/mac/                      # macOS 独立 App 源码(main.swift/Info.plist/build.sh → 红果短剧.app, 不入库)
deploy/                       # 服务器部署: systemd 单元 + deploy-server.sh + OpenResty 片段
bin/                          # hongguotv-core(不入库), hongguotv-core-linux-amd64
backend/engine_go.py          # Go 引擎适配器(本地维护)
backend/desktop_account_go.py# 账号路由·Go 版(本地维护)
backend/hongguo.py            # 旧直连实现 + 末尾的引擎切换开关
backend/server.py             # FastAPI 路由
backend/web/index.html        # Web UI
backend/sign/…                # 旧 unidbg 链(--engine unidbg 才用)
data/                         # 运行时生成: core/ (核心数据, 账号), downloads/, session-key.txt, core.log
```

## 上游与固定版本

| 仓库 | 用途 | 固定 |
|---|---|---|
| [aston314/hongguo-tv](https://github.com/aston314/hongguo-tv) | Go 核心源码（GPL-3.0，见 `THIRD_PARTY_NOTICES.md` 与其 LICENSE） | commit `c7301bd`（v0.2.187，2026-12-02），见 `scripts/build-core.sh` 的 `PINNED_COMMIT` |
| [aston314/hongguo-tv-releases](https://github.com/aston314/hongguo-tv-releases) | 上游发行包（Android TV / webOS / Mac / Windows / Linux）与 resolver-profile 更新源 | 核心运行时自动拉 profile 更新（有 ghfast 镜像回退），内嵌 builtin 可离线 |
| [kiroswu/hongguo-shortdramabox](https://github.com/kiroswu/hongguo-shortdramabox) | React 19 + Vite 皮肤，只作 UI 参考，未接入 | — |
| [yangbin1322/hongguo-player](https://github.com/yangbin1322/hongguo-player) | Win/macOS 桌面客户端，只作参考，未接入 | — |

换上游版本：改 `PINNED_COMMIT` → `scripts/build-core.sh` → `scripts/smoke.sh` 全绿再提交。

## 与 Windows 版的差异/裁剪

- **无老板键/托盘**：那是 Tauri 壳的功能；浏览器版用 Cmd+H/Cmd+Q。
- **无 `/desktop/hls` 会话播放器**：用 `/stream` 直链。
- **无自动更新**：`/desktop/update/*` 指向 dddmiku 的 Windows exe，macOS 版忽略。
- `os.startfile`（Windows 打开文件）等 3 处 Windows 调用在 `/stream` 链路上不被触及，无需改动。

## 已知坑

- 核心 `play/info` **必须带 `series_id`**（缺了回 502 `PLAYBACK_PREPARE_FAILED`）；`engine_go.py` 维护 vid→series_id 索引兜底，`/stream?vid=` 对没解析过的 vid 会报「缺少 series_id」。
- 核心的媒体任务在内存里（LRU），重启/淘汰后旧 path 404；`/stream` 遇 404 会清缓存重解析一次。
- `bin/hongguotv-core` 不入库（22MB）；`scripts/build-core.sh` 可重建。GitHub 下载 release 附件常限速，所以不走 Releases 下载二进制。
- 旧链：signer 的 cwd 必须是 `backend/sign/`，macOS `/usr/bin/java` 是 stub，`find_java()` 会跳过它。
- `av==18.1.0` 已被 PyPI yank（音频双释放崩溃），`start.sh` 钉 `18.1.1`。

## 法律

仅供个人学习研究。红果品牌与剧集内容归字节跳动/权利方所有；Go 核心来自 aston314/hongguo-tv（GPL-3.0），旧签名 jar 与设备身份文件来自公开发行的 Windows 安装包，版权归原作者。请勿用于商业用途或大规模分发。
