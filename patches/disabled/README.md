# 停用的补丁（build-core.sh 只应用 patches/*.patch，不会碰这个目录）

## 0009-media-cdn-http11.patch（2026-12-24 停用）
动机：核心到媒体 CDN 的 HTTP/2 连接报 `protocol error: received DATA after END_STREAM`，分块重试 3 次都失败后
Range 响应中途断掉 → 网页端 `Response content shorter than Content-Length` → 电视 WebView 自己反复重发 Range →
600/分钟限流桶打满 → 按下一集 `/play` 直接 429。补丁让媒体拉取只走 HTTP/1.1（含单测）。

停用原因：**线上 A/B 实测该二进制解析播放模型大面积失败**（`VIDEO_MODEL_EMPTY` / `DEVICE_REGISTER_INVALID`；
同窗口双实例交替测：带 0009 的 ok 4/16、0/16、5/16、1/16，不带 0009 的 ok 16/16、16/16、32/32），
而单独保留其中一处改动（只改整集下载客户端 / 只改 Range 拉取客户端）的两个变体都 16/16——
两处一起改才出问题，机制未查明（模型接口本身不经过这两个客户端，Go 代码路径上找不到关联）。
已回滚到 `hongguotv-core.bak-20261224-pre0009`（= 13:38 的 0.2.196+0008，sha dbd876a78b1b8468），失败剧全部恢复 ok；
坏二进制留作 `/opt/hongguo/bin/hongguotv-core.bad-20261224-0009` 供复现。

替代方案（已上线，纯网页端）：`backend/engine_go.py` 的 `/stream` 生成器在核心响应中途断掉时，自己向核心
续拉剩余字节继续发（≤3 次，带 If-Range），客户端永远拿到完整响应；限流把 `/stream` 拆到单独的媒体桶。

再想动核心的 HTTP 版本：先在服务器 8798/8799 起两个实例（各自全新 data-dir）对同一批剧交替测，
16 个全绿（含 7721091749283646489、7712491591448923161、7717873180605434905、7703519230892723224）再考虑。
