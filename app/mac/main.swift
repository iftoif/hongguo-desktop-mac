// 红果短剧 · macOS 独立 App(WKWebView 壳)
// 本地维护: 把自托管的 Web UI(backend/web/index.html) 装进原生窗口, 并负责拉起/回收本地服务栈。
//
// 启动流程: 读 defaults(可选 serverURL) → 若配置了远程服务器就直接加载它(不拉本地服务);
//          否则检查 http://127.0.0.1:8787/ui, 不通就 spawn `start.sh 8787 --no-browser`(子进程, 退出时回收), 轮询到通再加载。
// 全屏:    WKPreferences.isElementFullscreenEnabled = true —— 页面里的 Fullscreen API(播放器容器全屏, 弹幕一起全屏, 连播不退出)才可用。
// 下载:    实现 WKDownloadDelegate, 把「另存为」的 mp4 存到 ~/Downloads。
// 构建:    app/mac/build.sh(swiftc + codesign, 不需要 Xcode 工程)
import AppKit
import WebKit
import Foundation

let dyldPath = Bundle.main.executablePath ?? ""
let appDir = URL(fileURLWithPath: dyldPath).deletingLastPathComponent().deletingLastPathComponent().deletingLastPathComponent()  // .app
let repoDefault = ProcessInfo.processInfo.environment["HONGGUO_HOME"] ?? "\(NSHomeDirectory())/Documents/hongguo-fusion/own"
let localBase = "http://127.0.0.1:8787"

func httpOk(_ url: String, timeout: Double = 2) -> Bool {
    guard let u = URL(string: url) else { return false }
    let sem = DispatchSemaphore(value: 0)
    var ok = false
    var req = URLRequest(url: u); req.timeoutInterval = timeout
    let t = URLSession.shared.dataTask(with: req) { _, resp, _ in if let c = (resp as? HTTPURLResponse)?.statusCode { ok = (100..<500).contains(c) }; sem.signal() }   // resp==nil(连不上)必须算失败
    t.resume(); _ = sem.wait(timeout: .now() + timeout + 1); return ok
}

final class AppDelegate: NSObject, NSApplicationDelegate, WKNavigationDelegate, WKUIDelegate, WKDownloadDelegate, WKScriptMessageHandler {
    var window: NSWindow!
    var web: WKWebView!
    var server: Process?
    var serverURL: String?
    var creds: URLCredential?

    func applicationDidFinishLaunching(_ notification: Notification) {
        let defaults = UserDefaults.standard
        let storedAddress = defaults.string(forKey: "serverURL")
        let normalizedAddress = storedAddress.flatMap { normalizeServerAddress($0) }
        serverURL = normalizedAddress
        if let s = serverURL, let u = URL(string: s), var comps = URLComponents(url: u, resolvingAgainstBaseURL: false) {
            // 只要解析出用户名就当凭据用; 无论有没有, 存给 web.url 的地址一律去掉 userinfo/fragment
            if let user = comps.user, !user.isEmpty { creds = URLCredential(user: user, password: comps.password ?? "", persistence: .forSession) }
            comps.user = nil; comps.password = nil; comps.fragment = nil
            serverURL = comps.string
        }
        NSLog("[hg] launch serverURL=%@ haveCreds=%d", serverURL ?? "(local)", creds == nil ? 0 : 1)   // serverURL 已不含凭据
        // 自愈: 存的地址格式不规范(多了空格/少了 scheme)时, 把规范化后的(仍含凭据)写回去
        if let raw = storedAddress, raw != (normalizedAddress ?? "") {
            defaults.set(normalizedAddress ?? "", forKey: "serverURL")
        }
        buildMenu()
        // 防 App Nap: 暂停时系统可能把网页/媒体进程挂起, 恢复播放后画面不刷新
        keepAwake = ProcessInfo.processInfo.beginActivity(options: [.userInitiatedAllowingIdleSystemSleep], reason: "播放器需随时响应恢复播放")
        // WebKit 的元素全屏窗口(WebCoreFullScreenWindow / 顶部 NSToolbarFullScreenWindow)里, 绿色缩放按钮默认不退出全屏:
        // 窗口成为 key 时把 缩放/关闭 按钮的 target 改成我们, 直接让页面退出全屏
        NotificationCenter.default.addObserver(forName: NSWindow.didBecomeKeyNotification, object: nil, queue: .main) { [weak self] n in
            guard let self = self, let w = n.object as? NSWindow else { return }
            let name = w.className
            guard name.contains("FullScreen") || name.contains("Fullscreen") else { return }
            // 只接管绿色缩放按钮; 红色关闭保持系统行为(元素全屏时 WebKit 自己的 _close: 会退出全屏, ⌘F 全屏时关窗口)
            if let b = w.standardWindowButton(.zoomButton) { b.target = self; b.action = #selector(self.exitFs(_:)); b.isEnabled = true }
        }

        let cfg = WKWebViewConfiguration()
        cfg.preferences.isElementFullscreenEnabled = true                    // Fullscreen API(容器全屏; 默认 NO), macOS 12.3+
        cfg.preferences.javaScriptCanOpenWindowsAutomatically = false
        cfg.mediaTypesRequiringUserActionForPlayback = []                // 连播时自动起播下一集
        cfg.websiteDataStore = .default()
        // 页面据此知道自己在 App 里: 全屏走"窗口全屏 + 播放器容器铺满", 不走 WebKit 元素全屏(那条路暂停久了恢复会卡画面)
        cfg.userContentController.add(self, name: "hg")
        cfg.userContentController.addUserScript(WKUserScript(source: "window.HGApp = true;", injectionTime: .atDocumentStart, forMainFrameOnly: true))
        web = WKWebView(frame: NSRect(x: 0, y: 0, width: 1280, height: 820), configuration: cfg)
        web.navigationDelegate = self
        web.uiDelegate = self
        web.customUserAgent = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15 HongguoApp/1.0"
        web.autoresizingMask = [.width, .height]

        window = NSWindow(contentRect: web.frame, styleMask: [.titled, .closable, .resizable, .miniaturizable, .fullSizeContentView],
                          backing: .buffered, defer: false)
        window.title = "红果短剧"
        window.contentView = web
        window.collectionBehavior = [.fullScreenPrimary]
        window.isReleasedWhenClosed = false
        window.center()
        window.makeKeyAndOrderFront(nil)
        NSApp.activate(ignoringOtherApps: true)
        // 窗口全屏状态变化(⌘F / 绿色按钮 / Esc 都是系统在处理) → 通知页面把播放器铺满或还原
        NotificationCenter.default.addObserver(forName: NSWindow.didEnterFullScreenNotification, object: window, queue: .main) { [weak self] _ in
            self?.web.evaluateJavaScript("try{window.hgWindowFs && hgWindowFs(true);}catch(e){}", completionHandler: nil)
        }
        NotificationCenter.default.addObserver(forName: NSWindow.didExitFullScreenNotification, object: window, queue: .main) { [weak self] _ in
            self?.web.evaluateJavaScript("try{window.hgWindowFs && hgWindowFs(false);}catch(e){}", completionHandler: nil)
        }

        if serverURL != nil {
            web.load(URLRequest(url: targetUIURL()!))  // 服务器模式(已去掉 userinfo)
        } else if httpOk("\(localBase)/ui") {
            web.load(URLRequest(url: URL(string: "\(localBase)/ui")!))  // 本地服务已在跑
        } else {
            web.loadHTMLString("<html><body style='background:#141414;color:#eee;font-family:-apple-system;padding:40px;font-size:16px'>"
                             + "正在启动本地服务(Go 核心 + API)… 首次构建可能需要一两分钟</body></html>", baseURL: nil)
            startLocalServer()
        }
    }

    func httpOkAsync(_ s: String, timeout: TimeInterval, _ done: @escaping (Bool) -> Void) {
        guard let u = URL(string: s) else { done(false); return }
        var req = URLRequest(url: u); req.timeoutInterval = timeout
        URLSession.shared.dataTask(with: req) { _, resp, _ in
            let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
            DispatchQueue.main.async { done((100..<500).contains(code)) }
        }.resume()
    }
    // UI 页面地址: 服务器模式取 serverURL(用户可能粘的是 .../ui 或 .../), 本地模式取 127.0.0.1:8787
    func targetUIURL() -> URL? {
        let base: String
        if let s = serverURL { base = s } else { base = localBase }
        guard var c = URLComponents(string: base) else { return nil }
        c.query = nil; c.fragment = nil                         // 粘贴的地址带 ?k=1 之类: 丢掉
        var path = c.path
        while path.hasSuffix("/") { path.removeLast() }        // 去掉末尾的 /
        if path.hasSuffix("/index.html") { path.removeLast("/index.html".count) }   // /ui/index.html → /ui → ""
        while path.hasSuffix("/") { path.removeLast() }
        if path.hasSuffix("/ui") { path.removeLast(3) }        // 粘贴时带了页面路径: 去掉, 统一拼 /ui
        c.path = path + "/ui"
        return c.url
    }
    // ---- 本地服务栈: ./start.sh 8787 --no-browser(它自己拉起/复用核心) ----
    func startLocalServer() {
        let repo = appDir.deletingLastPathComponent().path  // .app 与 start.sh 同目录时; 否则用默认仓库路径
        let home = FileManager.default.fileExists(atPath: repo + "/start.sh") ? repo : repoDefault
        let p = Process()
        p.executableURL = URL(fileURLWithPath: "/bin/zsh")
        p.arguments = ["-lc", "cd '\(home)' && exec ./start.sh 8787 --no-browser"]
        // 日志文件不存在时 FileHandle(forWritingAtPath:) 返回 nil → 日志全丢; 先创建再追加写
        let logPath = home + "/data/app.log"
        try? FileManager.default.createDirectory(atPath: home + "/data", withIntermediateDirectories: true)
        if !FileManager.default.fileExists(atPath: logPath) { FileManager.default.createFile(atPath: logPath, contents: nil) }
        let logFH = FileHandle(forWritingAtPath: logPath); try? logFH?.seekToEnd()
        p.standardOutput = logFH ?? .nullDevice
        p.standardError = p.standardOutput
        do { try p.run(); server = p } catch {
            web.loadHTMLString("<html><body style='background:#141414;color:#f66;padding:40px'>启动失败: \(error)<br>仓库路径: \(home)</body></html>", baseURL: nil)
            return
        }
        var tries = 0
        var checking = false
        // 异步探测: 同步 httpOk 会在主线程上阻塞到 4 秒/次, 整个启动期间界面转彩球
        Timer.scheduledTimer(withTimeInterval: 1.0, repeats: true) { [weak self] t in
            guard let self = self else { t.invalidate(); return }
            if checking { return }
            tries += 1
            if tries > 240 || !p.isRunning {
                t.invalidate(); self.web.loadHTMLString("<html><body style='background:#141414;color:#f66;padding:40px'>本地服务未能启动, 看 \(home)/data/app.log 与 data/core.log</body></html>", baseURL: nil)
                return
            }
            checking = true
            self.httpOkAsync(localBase + "/ui", timeout: 3) { [weak self] ok in
                guard let self = self else { return }
                checking = false
                if ok { t.invalidate(); self.web.load(URLRequest(url: self.targetUIURL()!)) }
            }
        }
    }

    func applicationWillTerminate(_ notification: Notification) {
        if let p = server, p.isRunning { p.terminate() }   // start.sh 收到 SIGTERM 后由 start_mac.py 回收核心(若非复用)
        if let a = keepAwake { ProcessInfo.processInfo.endActivity(a); keepAwake = nil }
    }
    func applicationShouldTerminateAfterLastWindowClosed(_ sender: NSApplication) -> Bool { true }

    // ---- 导航: 外站链接丢给默认浏览器; 本地/服务器地址放行 ----
    func webView(_ webView: WKWebView, decidePolicyFor navigationAction: WKNavigationAction, decisionHandler: @escaping (WKNavigationActionPolicy) -> Void) {
        guard let url = navigationAction.request.url else { decisionHandler(.cancel); return }
        if let scheme = url.scheme, scheme == "http" || scheme == "https" {
            let host = url.host ?? ""
            let remote = serverURL.flatMap { URL(string: $0)?.host } ?? nil
            if host == "127.0.0.1" || host == "localhost" || (remote != nil && host == remote) {
                // <a download> 「另存为」: 交给 WKDownload(存到 ~/Downloads)
                decisionHandler(navigationAction.shouldPerformDownload ? .download : .allow); return
            }
            NSWorkspace.shared.open(url); decisionHandler(.cancel); return
        }
        decisionHandler(.allow)
    }

    // 目标 _blank / window.open → 同一窗口打开(我们只开一扇)
    func webView(_ webView: WKWebView, createWebViewWith configuration: WKWebViewConfiguration, for navigationAction: WKNavigationAction, windowFeatures: WKWindowFeatures) -> WKWebView? {
        if let url = navigationAction.request.url { webView.load(URLRequest(url: url)) }
        return nil
    }

    // ---- 服务器模式: Basic Auth 挑战 → 弹框要一次, 会话内复用 ----
    // 只对我们自己的服务器(127.0.0.1 / 配置的 serverURL 主机)弹框; 封面 CDN(douyinpic/byteimg 等)的 401 一律取消,
    // 否则每张封面弹一个"服务器需要登录", 叠成一摞。
    func webView(_ webView: WKWebView, didReceive challenge: URLAuthenticationChallenge, completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        // 只有 HTTP Basic 才是我们的事; TLS 服务器信任等其它挑战交给系统(以前一律 cancel, 会让 https 封面/头像握手失败)
        guard challenge.protectionSpace.authenticationMethod == NSURLAuthenticationMethodHTTPBasic else { completionHandler(.performDefaultHandling, nil); return }
        let space = challenge.protectionSpace
        let host = space.host.lowercased(), port = space.port
        let remoteURL = serverURL.flatMap { URL(string: $0) }
        let remote = (remoteURL?.host ?? "").lowercased()
        let local = URL(string: localBase)!
        // 本机服务只有在"本地模式"(没配 serverURL)时才认: 服务器模式下的凭据是远端的, 不能发给本机 8787 上的任何服务
        let isLocal = serverURL == nil && (host == "127.0.0.1" || host == "localhost" || host == "::1") && port == (local.port ?? 80)
        let isRemote = remote != "" && host == remote && port == (remoteURL?.port ?? ((remoteURL?.scheme ?? "").lowercased() == "https" ? 443 : 80))
        let ours = isLocal || isRemote   // 凭据只发给本机服务或配置的那台服务器那个端口
        NSLog("[hg] auth challenge host=%@:%d prevFail=%d haveCreds=%d", space.host, port, challenge.previousFailureCount, creds == nil ? 0 : 1)
        guard ours else { completionHandler(.performDefaultHandling, nil); return }
        if challenge.previousFailureCount > 0 { creds = nil }
        if challenge.previousFailureCount >= 3 { completionHandler(.cancelAuthenticationChallenge, nil); return }  // 连错 3 次不再弹
        if let c = creds { completionHandler(.useCredential, c); return }
        let alert = NSAlert(); alert.messageText = "服务器需要登录"; alert.informativeText = challenge.protectionSpace.host
        alert.addButton(withTitle: "确定"); alert.addButton(withTitle: "取消")
        alert.accessoryView = makeAuthForm()
        if alert.runModal() == .alertFirstButtonReturn, let c = formCredential() { creds = c; completionHandler(.useCredential, c) } else { completionHandler(.cancelAuthenticationChallenge, nil) }
    }
    var userField: NSTextField!, passField: NSSecureTextField!
    func makeAuthForm() -> NSView {
        let v = NSView(frame: NSRect(x: 0, y: 0, width: 240, height: 60))
        userField = NSTextField(frame: NSRect(x: 60, y: 30, width: 180, height: 22)); userField.placeholderString = "用户名"
        passField = NSSecureTextField(frame: NSRect(x: 60, y: 2, width: 180, height: 22))
        let l1 = NSTextField(labelWithString: "用户名"); l1.frame = NSRect(x: 0, y: 33, width: 55, height: 16)
        let l2 = NSTextField(labelWithString: "密码"); l2.frame = NSRect(x: 0, y: 5, width: 55, height: 16)
        [userField, passField, l1, l2].forEach { v.addSubview($0) }   // 用 frame 布局, 不要关 autoresizing(没加约束会被压扁)
        v.widthAnchor.constraint(greaterThanOrEqualToConstant: 240).isActive = true; v.heightAnchor.constraint(equalToConstant: 60).isActive = true
        return v
    }
    func formCredential() -> URLCredential? {
        let u = userField.stringValue.trimmingCharacters(in: .whitespaces)
        guard !u.isEmpty else { return nil }
        return URLCredential(user: u, password: passField.stringValue, persistence: .forSession)
    }

    // ---- 下载(另存为): 直接送 ~/Downloads ----
    func webView(_ webView: WKWebView, navigationAction: WKNavigationAction, didBecome download: WKDownload) { download.delegate = self }
    func webView(_ webView: WKWebView, navigationResponse: WKNavigationResponse, didBecome download: WKDownload) { download.delegate = self }
    func download(_ download: WKDownload, decideDestinationUsing response: URLResponse, suggestedFilename: String, completionHandler: @escaping (URL?) -> Void) {
        var name = suggestedFilename.isEmpty ? "hongguo.mp4" : suggestedFilename
        if (name as NSString).pathExtension.isEmpty { name += ".mp4" }
        let dir = FileManager.default.urls(for: .downloadsDirectory, in: .userDomainMask)[0]
        var dest = dir.appendingPathComponent(name); let base = (name as NSString).deletingPathExtension, ext = (name as NSString).pathExtension
        var i = 1
        while FileManager.default.fileExists(atPath: dest.path) { dest = dir.appendingPathComponent("\(base) (\(i)).\(ext)"); i += 1 }   // WKDownload 不覆盖同名文件(第二次「另存为」会静默失败)
        completionHandler(dest)
    }
    func download(_ download: WKDownload, didReceive challenge: URLAuthenticationChallenge, completionHandler: @escaping (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        // 下载请求也会遇到 Basic Auth: 用同一套处理
        webView(web, didReceive: challenge, completionHandler: completionHandler)
    }
    func download(_ download: WKDownload, didFailWithError error: Error, resumeData: Data?) {
        NSLog("[hg] download failed: %@", String(describing: error))
        let a = NSAlert(); a.messageText = "下载失败"; a.informativeText = String(describing: error); a.addButton(withTitle: "好"); a.runModal()
    }
    func download(_ download: WKDownload, didFinishDownloadingTo location: URL) {
        // 下载完成: 在 Finder 里定位文件(替代已弃用的 NSUserNotification)
        NSWorkspace.shared.activateFileViewerSelecting([location])
    }

    var failCount = 0
    var navGen = 0                       // 每次 didFinish/失败自增: 延迟的重载闭包发现自己过期就不动
    var keepAwake: NSObjectProtocol?   // beginActivity 的令牌必须持有, 否则 ARC 立刻释放 = 活动 assertion 立刻结束
    func webView(_ webView: WKWebView, didFailProvisionalNavigation navigation: WKNavigation!, withError error: Error) {
        let ns = error as NSError
        // 外链在本 App 里被 decidePolicy 取消(我们在 Finder/浏览器打开)会回调 -999: 不是故障, 不能累计
        if ns.code == NSURLErrorCancelled || (ns.domain == "WebKitErrorDomain" && ns.code == 102) { return }
        NSLog("[hg] fail provisional url=%@ err=%@", webView.url?.absoluteString ?? "-", String(describing: error))
        navGen += 1                      // 这次失败让之前排队的延迟重载作废
        failCount += 1
        if let s = serverURL, failCount >= 3 {   // 服务器模式连不上: 别无限重载, 给出原因和改地址入口
            web.loadHTMLString("<html><body style='background:#141414;color:#eee;font-family:-apple-system;padding:40px;font-size:16px;line-height:1.6'>连不上服务器 <b>\(s)</b><br><span style='color:#f88'>\(error.localizedDescription)</span><br><br>请检查服务器是否在线、局域网是否通; 菜单「红果短剧 → 服务器地址…」(⌘,) 可改地址, 留空则回到本机模式。</body></html>", baseURL: nil)
            return
        }
        // 本地服务刚重启时页面会短暂连不上: 1 秒后自动重载一次
        if serverURL == nil && failCount >= 30 {   // 本地服务一直起不来也别无限重载(startLocalServer 自己有 240 次探测与失败页)
            return
        }
        let gen = navGen
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.5) { [weak self] in
            guard let s = self, s.navGen == gen else { return }   // 期间已成功/又失败: 这次作废
            // 首次就没加载出来时 web.url 还是 nil, reload() 是空操作 → 必须重新 load 目标地址
            if (s.web.url == nil || s.web.url?.scheme == "about"), let t = s.targetUIURL() { s.web.load(URLRequest(url: t)) }
            else if s.web.url != nil { s.web.reload() }
        }
    }
    func webView(_ webView: WKWebView, didFinish navigation: WKNavigation!) {
        failCount = 0; navGen += 1
        NSLog("[hg] didFinish url=%@", webView.url?.absoluteString ?? "-")
        webView.evaluateJavaScript("try{localStorage.removeItem('nativeFS');}catch(e){}", completionHandler: nil)   // 旧开关已废: App 全屏统一走窗口全屏+容器铺满
        if let w = webView.window, w.styleMask.contains(.fullScreen) { webView.evaluateJavaScript("try{window.hgWindowFs && hgWindowFs(true);}catch(e){}", completionHandler: nil) }   // 全屏中刷新/⌘F 后才加载: 页面不会收到 didEnterFullScreen, 这里补同步
    }
    func webView(_ webView: WKWebView, didFail navigation: WKNavigation!, withError error: Error) {
        NSLog("[hg] fail url=%@ err=%@", webView.url?.absoluteString ?? "-", String(describing: error))
    }

    // ---- 菜单 / 工具栏 ----
    func buildMenu() {
        let main = NSMenu()
        let appItem = NSMenuItem(); let appMenu = NSMenu()
        appMenu.addItem(withTitle: "关于红果短剧", action: #selector(NSApplication.orderFrontStandardAboutPanel(_:)), keyEquivalent: "")
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "服务器地址…", action: #selector(setServer), keyEquivalent: ",")
        appMenu.addItem(.separator())
        appMenu.addItem(withTitle: "退出红果短剧", action: #selector(NSApplication.terminate(_:)), keyEquivalent: "q")
        appItem.submenu = appMenu; main.addItem(appItem)
        let winItem = NSMenuItem(); let winMenu = NSMenu(title: "窗口")
        winMenu.addItem(withTitle: "重新加载", action: #selector(reload), keyEquivalent: "r")
        winMenu.addItem(withTitle: "全屏", action: #selector(NSWindow.toggleFullScreen(_:)), keyEquivalent: "f")
        winMenu.addItem(withTitle: "最小化", action: #selector(NSWindow.performMiniaturize(_:)), keyEquivalent: "m")
        winItem.submenu = winMenu; main.addItem(winItem)
        let editItem = NSMenuItem(); let editMenu = NSMenu(title: "编辑")
        editMenu.addItem(withTitle: "拷贝", action: #selector(NSText.copy(_:)), keyEquivalent: "c")
        editMenu.addItem(withTitle: "粘贴", action: #selector(NSText.paste(_:)), keyEquivalent: "v")
        editMenu.addItem(withTitle: "全选", action: #selector(NSText.selectAll(_:)), keyEquivalent: "a")
        editItem.submenu = editMenu; main.addItem(editItem)
        NSApp.mainMenu = main
    }
    @objc func reload() {
        navGen += 1                      // 用户手动重载: 之前排队的延迟重载作废
        // 停在错误页/空白页时 reload 会重载 about:blank → 改为重新 load 目标地址
        if web.url == nil || web.url?.scheme == "about", let t = targetUIURL() { web.load(URLRequest(url: t)); return }
        web.reload()
    }
    // 页面 → App: {cmd:'fs', on:true/false} 请求进入/退出窗口全屏
    func userContentController(_ userContentController: WKUserContentController, didReceive message: WKScriptMessage) {
        guard message.name == "hg", message.frameInfo.isMainFrame, let body = message.body as? [String: Any], body["cmd"] as? String == "fs", let on = body["on"] as? Bool else { return }   // 只认主框架的 fs 消息(cmd 必须是 fs: keep 等别的消息在这里忽略); on 必须是布尔
        // 来源必须和当前页面同源(页面里若有第三方子框架, 它也能调这个 handler 切窗口全屏)
        guard let u = web.url, let h = u.host else { return }   // 页面地址都取不到: 不放行
        let o = message.frameInfo.securityOrigin, dp = (u.scheme?.lowercased() == "https") ? 443 : 80
        let oPort = o.port == 0 ? dp : Int(o.port)   // 默认端口(80/443)在 WKSecurityOrigin 里报成 0
        guard o.protocol.caseInsensitiveCompare(u.scheme ?? "") == .orderedSame, o.host.caseInsensitiveCompare(h) == .orderedSame, oPort == (u.port ?? dp) else { return }
        DispatchQueue.main.async { [weak self] in
            guard let w = self?.window else { return }
            if w.styleMask.contains(.fullScreen) != on { w.toggleFullScreen(nil) }
        }
    }
    @objc func exitFs(_ sender: Any?) {   // 系统绿色缩放按钮 → 退出全屏(容器全屏 / ⌘F 窗口全屏 都认)
        web.evaluateJavaScript("(()=>{try{const f=document.fullscreenElement||document.webkitFullscreenElement; if(!f) return 'none'; const r=(document.exitFullscreen||document.webkitExitFullscreen).call(document); r&&r.catch&&r.catch(()=>{}); return 'exiting';}catch(e){return 'err'}})()") { [weak self] r, _ in
            if (r as? String) != "exiting", let w = self?.web.window, w.styleMask.contains(.fullScreen) { w.toggleFullScreen(nil) }   // ⌘F 的窗口全屏: 绿色按钮退全屏
        }
    }
    // JS 的 alert/confirm: 设了 uiDelegate 却不实现这两个, WebKit 会把 alert 吞掉、confirm 一律当 false
    func webView(_ webView: WKWebView, runJavaScriptAlertPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping () -> Void) {
        let a = NSAlert(); a.messageText = "提示"; a.informativeText = message; a.addButton(withTitle: "好"); a.runModal(); completionHandler()
    }
    func webView(_ webView: WKWebView, runJavaScriptConfirmPanelWithMessage message: String, initiatedByFrame frame: WKFrameInfo, completionHandler: @escaping (Bool) -> Void) {
        let a = NSAlert(); a.messageText = "确认"; a.informativeText = message; a.addButton(withTitle: "确定"); a.addButton(withTitle: "取消")
        completionHandler(a.runModal() == .alertFirstButtonReturn)
    }
    @objc func setServer() {
        let alert = NSAlert(); alert.messageText = "服务器地址"; alert.informativeText = "留空 = 本机服务(start.sh); 填 http://192.168.11.120:8788 则直连服务器(不拉本地服务)。\n可带凭据 http://用户:密码@192.168.11.120:8788, 这样 Basic Auth 不再弹框。重启后生效。"
        let tf = NSTextField(frame: NSRect(x: 0, y: 0, width: 340, height: 22)); tf.stringValue = UserDefaults.standard.string(forKey: "serverURL") ?? ""; tf.placeholderString = "http://用户:密码@192.168.11.120:8788"
        alert.accessoryView = tf; alert.addButton(withTitle: "保存"); alert.addButton(withTitle: "取消")
        if alert.runModal() == .alertFirstButtonReturn {
            let input = tf.stringValue.trimmingCharacters(in: .whitespacesAndNewlines)
            if input.isEmpty { UserDefaults.standard.set("", forKey: "serverURL"); return }   // 留空 = 本机模式
            guard let norm = normalizeServerAddress(input), let u = URL(string: norm), u.host != nil else {
                let bad = NSAlert(); bad.messageText = "地址看不懂"; bad.informativeText = "请填 http://主机:端口 (可写成 http://用户:密码@主机:端口), 不要有空格。"
                bad.addButton(withTitle: "好"); bad.runModal(); return
            }
            UserDefaults.standard.set(norm, forKey: "serverURL")   // 记住: 下次启动直接用, 不用再填
        }
    }
}

// 容错解析服务器地址: 去首尾空白; 取其中像 URL 的片段(用户可能在已填好的地址前又粘了一遍); 没 scheme 的补 http://
func normalizeServerAddress(_ raw: String) -> String? {
    let s = raw.trimmingCharacters(in: .whitespacesAndNewlines)
    if s.isEmpty { return nil }
    var candidate = s
    if let r = s.range(of: #"https?://[^\s]+"#, options: .regularExpression) {
        candidate = String(s[r])
    } else if let last = s.split(whereSeparator: { $0.isWhitespace }).last {
        candidate = "http://" + last
    }
    guard let u = URL(string: candidate), let scheme = u.scheme?.lowercased(), scheme == "http" || scheme == "https", u.host != nil else { return nil }
    return candidate
}

// ---- 启动 ----
let app = NSApplication.shared
let delegate = AppDelegate()
app.delegate = delegate
app.setActivationPolicy(.regular)
app.run()
