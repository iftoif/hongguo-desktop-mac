// 红果短剧 · Android TV 壳: 一个全屏 WebView, 加载自家服务器(http://192.168.11.120:8788/ui, Basic Auth)。
// 不依赖 AndroidX/Gradle: build.sh 用 aapt2 + ecj + d8 + apksigner 直接出 APK。
//
// 全部用匿名内部类而非 lambda: 用 ecj + android.jar 当 bootclasspath 编译时, android.jar 里没有 LambdaMetafactory。
// 与页面的约定(backend/web/index.html):
//   - 页面靠 UA 里的 "; wv)" 识别自己是壳 → 全屏走"容器铺满(cssfs)", 不走 WebKit 元素全屏;
//     页面调用 webkit.messageHandlers.hg.postMessage({cmd:'fs',on}) → 这里注入的垫片转给 HGAndroid.fs()
//   - 播放中页面调 HGAndroid.keepScreenOn(true/false) → 不让电视/盒子息屏
//   - 遥控器: 页面给可点的 div 补了 tabindex, Enter/空格=点击; 这里只管 Back: 退出全屏 → 关详情 → 退出 App
//   - 菜单键: 打开服务器设置(地址/账号/密码)
package com.hongguo.tv;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.text.InputType;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.ConsoleMessage;
import android.webkit.HttpAuthHandler;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import android.view.inputmethod.EditorInfo;

import java.util.ArrayList;

public class MainActivity extends Activity {
    private static final String TAG = "hongguo-tv";
    static final String DEFAULT_URL = "http://192.168.11.120:8788/ui";
    // 页面在 HGAPP 模式下用 webkit.messageHandlers.hg.postMessage 发全屏请求; Android 没有这个对象, 注入垫片转到 HGAndroid
    private static final String SHIM = "(function(){window.webkit=window.webkit||{};window.webkit.messageHandlers=window.webkit.messageHandlers||{};"
        + "window.webkit.messageHandlers.hg={postMessage:function(m){try{if(m&&m.cmd==='fs'&&window.HGAndroid){HGAndroid.fs(!!m.on);}}catch(e){}}};})();";

    private FrameLayout root;
    private WebView web;
    private View customView;
    private WebChromeClient.CustomViewCallback customCb;
    private SharedPreferences sp;
    private boolean inFs;
    private AlertDialog settingsDlg;   // 只允许一个设置对话框(并发 401 以前会叠好几个)
    private boolean backPending;       // 返回键的 JS 判断在途: 连按两下不重复处理
    private int authTries;             // 本次加载里兜底重试了几次凭据(防 401 死循环)

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("hg", MODE_PRIVATE);
        if (!sp.contains("url")) sp.edit().putString("url", DEFAULT_URL).apply();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        web = new WebView(this);
        root.addView(web, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        setContentView(root);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setMediaPlaybackRequiresUserGesture(false);   // 连播/切集自动起播
        s.setSupportZoom(false);
        s.setBuiltInZoomControls(false);
        s.setUseWideViewPort(true);
        s.setLoadWithOverviewMode(true);
        s.setTextZoom(100);
        s.setAllowFileAccess(false);
        s.setAllowContentAccess(false);
        s.setJavaScriptCanOpenWindowsAutomatically(false);
        s.setSupportMultipleWindows(false);
        s.setUserAgentString(s.getUserAgentString() + " HGApp/1");   // 页面靠这个后缀识别"在壳里"(实测这台 WebView 的 UA 没有 wv 标记), 全屏走容器铺满
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) WebView.setWebContentsDebuggingEnabled(true);   // 自装包是 debuggable: adb forward 后可 CDP 调页面; 正式(非 debug)包不开
        web.setWebViewClient(new Client());
        web.setWebChromeClient(new Chrome());
        web.addJavascriptInterface(new Bridge(), "HGAndroid");
        setImmersive();

        if (sp.getString("user", "").isEmpty()) {
            // 不能在 onCreate 里直接弹: 此时 Activity 窗口还没拿到焦点, 对话框窗口不会成为焦点窗口 → 遥控器按键全打到后面的 WebView 上(模拟器实测)。
            // 等窗口拿到焦点再弹。
            pendingSettingsMsg = "首次使用：填服务器地址和登录账号";
        } else load();
    }
    private String pendingSettingsMsg;

    // 精确比对 scheme + host + port(整数比较, 不用字符串前缀: "http://host:8788" + "@evil.com/" 这种 userinfo 花招能骗过 startsWith)
    private static int effectivePort(Uri u) { int p = u.getPort(); if (p > 0) return p; return "https".equalsIgnoreCase(u.getScheme()) ? 443 : 80; }   // 没写端口 = 默认端口(http://h:80 和 http://h 是同一个 origin)
    private static String hostOf(Uri u) { String h = u.getHost(); return (h == null || h.isEmpty()) ? null : h; }   // Uri.parse("http://").getHost() 是空串不是 null
    private boolean isSameOrigin(String url) {
        try {
            Uri a = Uri.parse(sp.getString("url", DEFAULT_URL)), b = Uri.parse(url);
            String ha = hostOf(a), hb = hostOf(b);
            if (ha == null || hb == null || b.getUserInfo() != null) return false;
            return eq(a.getScheme(), b.getScheme()) && ha.equalsIgnoreCase(hb) && effectivePort(a) == effectivePort(b);
        } catch (Exception e) { return false; }
    }
    private static boolean eq(String a, String b) { return a == null ? b == null : a.equalsIgnoreCase(b); }
    private String serverHost() { try { return Uri.parse(sp.getString("url", DEFAULT_URL)).getHost(); } catch (Exception e) { return null; } }
    // 凭据绑定到 origin: 用户只改地址不重输账号时, 旧密码不能跟着 Authorization 头发给新主机
    private static String originOf(String url) {
        try { Uri u = Uri.parse(url); String h = hostOf(u); if (h == null || u.getScheme() == null) return ""; return u.getScheme().toLowerCase() + "://" + h.toLowerCase() + ":" + effectivePort(u); } catch (Exception e) { return ""; }
    }

    private void load() {
        String url = sp.getString("url", DEFAULT_URL);
        String user = sp.getString("user", ""), pass = sp.getString("pass", "");
        authTries = 0;
        if (!sp.contains("cred_origin")) sp.edit().putString("cred_origin", user.isEmpty() ? "" : originOf(url)).apply();   // 旧版本存的配置: 按当前地址补记
        if (!user.isEmpty() && originOf(url).equals(sp.getString("cred_origin", ""))) {
            String tok = android.util.Base64.encodeToString((user + ":" + pass).getBytes(), android.util.Base64.NO_WRAP);   // java.util.Base64 要 API 26, 老盒子没有
            java.util.Map<String, String> h = new java.util.HashMap<>();
            h.put("Authorization", "Basic " + tok);
            web.loadUrl(url, h);   // 首屏带头; 页内 fetch/图片走下面的 onReceivedHttpAuthRequest, WebView 会记住凭据
        } else web.loadUrl(url);
    }

    private void setImmersive() {
        Window w = getWindow();
        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(false);
            WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                c.setSystemBarsBehavior(WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                c.hide(WindowInsets.Type.systemBars());
            }
        } else {
            w.getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION | View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            setImmersive();
            if (pendingSettingsMsg != null) { final String m = pendingSettingsMsg; pendingSettingsMsg = null; root.post(new Runnable() { @Override public void run() { showSettings(m, null); } }); }   // 等这一帧布局完再弹
        }
    }

    private boolean resumed = false, wantKeep = false;   // wantKeep: 页面想要的常亮状态; 不在前台时只记不设, 回到前台再套
    private void setKeepScreen(boolean on) {
        wantKeep = on;
        if (!resumed) { getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); return; }   // 排到 onPause 之后的 keep(true) 不能把常亮又打开
        if (wantKeep) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // ---- 遥控器 Back: 退出全屏 → 关详情页 → 退出 App ----
    @Override
    public void onBackPressed() {
        if (customView != null) { hideCustom(); return; }
        if (web == null || backPending || isFinishing() || isDestroyed()) return;
        backPending = true;
        // 页面统一入口 hgBack(): 全屏 → 弹幕设置面板 → 详情页, 逐级退; 没有可退的再让系统退(退出 App)
        // 老版本页面没有 hgBack: 退回"退 CSS 全屏 + 关详情"的老接口, 都没有再让系统退
        web.evaluateJavascript("(typeof hgBack==='function' && hgBack()) === true || (typeof hgBack!=='function' && (function(){ try{ var m=document.querySelector('#modal'); if(window.exitCssFs){ exitCssFs(); } if(window.closeModal && m){ closeModal(); } return !!(m && getComputedStyle(m).display!=='none'); }catch(e){ return false; } })())", new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String handled) {
                backPending = false;
                if (!"true".equals(handled) && !isFinishing() && !isDestroyed()) MainActivity.super.onBackPressed();
            }
        });
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_MENU) { showSettings(null, null); return true; }
        return super.onKeyDown(code, e);
    }

    @Override
    protected void onPause() { resumed = false; if (web != null) web.onPause(); setKeepScreen(false); super.onPause(); }
    @Override
    protected void onResume() { super.onResume(); resumed = true; if (wantKeep) setKeepScreen(true); if (web != null) web.onResume(); }   // 播放中切出去再回来: 视频还在放, 常亮要补上
    @Override
    protected void onDestroy() {
        if (settingsDlg != null) { try { settingsDlg.dismiss(); } catch (Exception ignored) {} settingsDlg = null; }
        if (web != null) { hideCustom(); web.stopLoading(); web.removeJavascriptInterface("HGAndroid"); web.setWebChromeClient(null); web.setWebViewClient(new WebViewClient()); root.removeView(web); web.destroy(); web = null; }
        super.onDestroy();
    }

    // ---- 服务器设置(地址/账号/密码): 首次启动、菜单键、或服务器要登录时弹 ----
    private void showSettings(String msg, HttpAuthHandler handler) {
        if (handler != null) { try { handler.cancel(); } catch (Exception ignored) {} }   // 调用方一律先 cancel: 保存后 load() 会整页重发
        if (isFinishing() || isDestroyed()) return;
        if (settingsDlg != null && settingsDlg.isShowing()) return;   // 已经开着: 不叠第二个
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        if (msg != null && !msg.isEmpty()) { TextView t = new TextView(this); t.setText(msg); t.setPadding(0, 0, 0, pad); box.addView(t); }
        final NavEditText eUrl = new NavEditText(this); eUrl.setHint("服务器地址"); eUrl.setSingleLine(true); eUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); eUrl.setImeOptions(EditorInfo.IME_ACTION_NEXT); eUrl.setText(sp.getString("url", DEFAULT_URL)); box.addView(eUrl);   // setSingleLine 必须在 setInputType 前面: 它会把输入类型设的转换(如密码掩码)换掉
        // 用户名框关掉联想(NO_SUGGESTIONS): 联想弹窗会抢走窗口焦点, 遥控器方向键就卡死在输入框里(模拟器实测)
        final NavEditText eUser = new NavEditText(this); eUser.setHint("用户名"); eUser.setSingleLine(true); eUser.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); eUser.setImeOptions(EditorInfo.IME_ACTION_NEXT); eUser.setText(sp.getString("user", "")); box.addView(eUser);
        final NavEditText ePass = new NavEditText(this); ePass.setHint("密码"); ePass.setSingleLine(true); ePass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD); ePass.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance()); ePass.setImeOptions(EditorInfo.IME_ACTION_DONE); ePass.setText(sp.getString("pass", "")); box.addView(ePass);   // 以前 setSingleLine 在后把掩码冲掉了: 密码在电视上明文显示
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle("红果短剧 · 服务器设置")
            .setView(box)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    if (web.getUrl() == null && !sp.getString("user", "").isEmpty()) load();   // 以前存过账号的首次启动点取消: 照常加载; 没账号就不加载(加载也只会再要登录), 菜单键可重开设置
                }
            })
            .setCancelable(false)
            .create();
        settingsDlg = dlg;
        final String[] credsEdited = {""};   // 用户这次有没有动过账号/密码框(动过才允许绑到新 origin)
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() { @Override public void onDismiss(DialogInterface d) { if (settingsDlg == dlg) settingsDlg = null; } });
        dlg.show();
        // 保存: 自己接管按钮(地址解析不出主机就不关对话框); 换了 origin 时账号密码已被清空(见下面的 TextWatcher), 必须重输
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View vw) {
                String url = eUrl.getText().toString().trim();
                if (!(url.length() >= 7 && url.substring(0, 7).equalsIgnoreCase("http://")) && !(url.length() >= 8 && url.substring(0, 8).equalsIgnoreCase("https://"))) url = "http://" + url;   // 大小写不敏感, 否则 HTTP://x 会被再拼一层
                if (hostOf(Uri.parse(url)) == null || Uri.parse(url).getUserInfo() != null) { Toast.makeText(MainActivity.this, "服务器地址无效", Toast.LENGTH_SHORT).show(); eUrl.requestFocus(); return; }
                String u = eUser.getText().toString().trim(), p = ePass.getText().toString();
                String co = originOf(url);
                if (!u.isEmpty() && !co.equals(sp.getString("cred_origin", "")) && credsEdited[0].isEmpty()) { u = ""; p = ""; }   // 换了服务器但账号密码是预填的旧值(没重输): 不保存, 让新服务器自己来要
                sp.edit().putString("url", url).putString("user", u).putString("pass", p).putString("cred_origin", u.isEmpty() ? "" : co).apply();
                web.clearCache(true);
                dlg.dismiss();
                load();
            }
        });
        // 地址改成别的服务器(origin 变了) → 清空预填的账号密码, 免得旧密码被存给新主机。
        // last 必须初始化成"打开对话框时的 origin": 监听器是在 setText 之后才挂的, 初始为 null 会把用户的第一次编辑/整段替换跳过去
        eUrl.addTextChangedListener(new android.text.TextWatcher() {
            String last = originOf(sp.getString("url", DEFAULT_URL));
            @Override public void beforeTextChanged(CharSequence c, int st, int n, int a) {}
            @Override public void onTextChanged(CharSequence c, int st, int b, int n) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                String t = e.toString().trim(), o = originOf(t.matches("(?i)[a-z]+://.*") ? t : "http://" + t);
                if (o.equals(last)) return;
                last = o;
                if (!o.equals(sp.getString("cred_origin", "")) && credsEdited[0].isEmpty()) { eUser.setText(""); ePass.setText(""); }
            }
        });
        android.text.TextWatcher markEdited = new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int st, int n, int a) {}
            @Override public void onTextChanged(CharSequence c, int st, int b, int n) { credsEdited[0] = "1"; }
            @Override public void afterTextChanged(android.text.Editable e) {}
        };
        eUser.addTextChangedListener(markEdited); ePass.addTextChangedListener(markEdited);
        // 软键盘打开时方向键会被输入法吃掉(模拟器实测), 所以还要接输入法自己的"下一项/完成"键: 地址 → 用户名 → 密码 → 保存
        eUrl.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { if ((id == EditorInfo.IME_ACTION_NEXT && (e == null || e.getAction() == KeyEvent.ACTION_DOWN)) || (id == EditorInfo.IME_NULL && e != null && e.getAction() == KeyEvent.ACTION_DOWN)) { eUser.requestFocus(); return true; } return false; }
        });
        eUser.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { if ((id == EditorInfo.IME_ACTION_NEXT && (e == null || e.getAction() == KeyEvent.ACTION_DOWN)) || (id == EditorInfo.IME_NULL && e != null && e.getAction() == KeyEvent.ACTION_DOWN)) { ePass.requestFocus(); return true; } return false; }
        });
        ePass.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { if ((id == EditorInfo.IME_ACTION_DONE && (e == null || e.getAction() == KeyEvent.ACTION_DOWN)) || (id == EditorInfo.IME_NULL && e != null && e.getAction() == KeyEvent.ACTION_DOWN)) { dlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); return true; } return false; }
        });
        // 首次使用: 焦点落到用户名(软键盘随之弹出); 以后(菜单键)改设置: 焦点到"保存", 不乱弹键盘。
        // 必须排在窗口第一次布局之后: 紧跟 show() 调用时偶尔被对话框的默认焦点(第一个输入框)盖掉(模拟器复现过两种落点)
        final boolean firstUse = sp.getString("user", "").isEmpty();
        dlg.getWindow().getDecorView().post(new Runnable() { @Override public void run() { try { if (firstUse) eUser.requestFocus(); else dlg.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus(); } catch (Exception ignored) {} } });
        // 方向键: 地址 → 用户名 → 密码 → 保存(回到上一个用 ↑), 由 NavEditText.dispatchKeyEventPreIme 抢在软键盘前面处理
        final View saveBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        eUrl.navDown = eUser; eUser.navUp = eUrl; eUser.navDown = ePass; ePass.navUp = eUser; ePass.navDown = saveBtn;
        saveBtn.setOnKeyListener(new View.OnKeyListener() {
            @Override public boolean onKey(View v, int code, KeyEvent e) { return e.getAction() == KeyEvent.ACTION_DOWN && code == KeyEvent.KEYCODE_DPAD_UP && ePass.requestFocus(); }
        });
    }

    // ---- 输入框: 抢在软键盘前面处理遥控器方向键 ----
    // 软键盘有输入连接时, DPAD 会先被输入法吃掉(拿去在自己的键盘里移动), View.OnKeyListener 根本轮不到;
    // View.OnKeyPreImeListener 是隐藏 API 不在 SDK 里, 所以用公开的 dispatchKeyEventPreIme 重写。
    static final class NavEditText extends android.widget.EditText {
        View navDown, navUp;
        NavEditText(android.content.Context c) { super(c); }
        private boolean imeOpen() {
            try {
                if (Build.VERSION.SDK_INT >= 30) { android.view.WindowInsets wi = getRootWindowInsets(); if (wi != null) return wi.isVisible(android.view.WindowInsets.Type.ime()); }
                android.graphics.Rect r = new android.graphics.Rect(); getWindowVisibleDisplayFrame(r);
                return getResources().getDisplayMetrics().heightPixels - r.bottom > 150;   // 老系统: 窗口被键盘压矮了
            } catch (Exception ex) { return false; }
        }
        @Override public boolean dispatchKeyEventPreIme(KeyEvent e) {
            if (e.getAction() == KeyEvent.ACTION_DOWN && !imeOpen()) {   // 软键盘开着: 方向键是键盘里选键用的, 不能抢
                if (e.getKeyCode() == KeyEvent.KEYCODE_DPAD_DOWN && navDown != null && navDown.requestFocus()) return true;
                if (e.getKeyCode() == KeyEvent.KEYCODE_DPAD_UP && navUp != null && navUp.requestFocus()) return true;
            }
            return super.dispatchKeyEventPreIme(e);
        }
    }

    // ---- 页面 → App ----
    private final class Bridge {
        @JavascriptInterface
        public void fs(final boolean on) { runOnUiThread(new Runnable() { @Override public void run() { inFs = on; setImmersive(); } }); }
        @JavascriptInterface
        public void keepScreenOn(final boolean on) { runOnUiThread(new Runnable() { @Override public void run() { setKeepScreen(on); } }); }
    }

    // ---- 页面里万一走了元素全屏(浏览器路径): 用原生全屏容器显示 ----
    private void hideCustom() {
        if (customView == null) return;
        root.removeView(customView); customView = null;
        if (customCb != null) { customCb.onCustomViewHidden(); customCb = null; }
        if (web != null) web.setVisibility(View.VISIBLE);
    }

    private final class Chrome extends WebChromeClient {
        @Override
        public void onShowCustomView(View v, CustomViewCallback cb) {
            if (customView != null) { cb.onCustomViewHidden(); return; }
            customView = v; customCb = cb;
            root.addView(v, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
            web.setVisibility(View.GONE);
        }
        @Override
        public void onHideCustomView() { hideCustom(); }
        @Override
        public boolean onConsoleMessage(ConsoleMessage m) { Log.i(TAG, "[js] " + m.message() + " @" + m.lineNumber()); return true; }
    }

    private final class Client extends WebViewClient {
        @Override
        public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) { authTries = 0; setKeepScreen(false); v.evaluateJavascript(SHIM, null); }
        @Override
        public void onPageFinished(WebView v, String url) { v.evaluateJavascript(SHIM, null); }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) { return overrideUrl(req.getUrl()); }
        @Override
        public boolean shouldOverrideUrlLoading(WebView v, String url) {   // API 21-23 只认这个老签名(API 24 起才调新的)
            return url == null || overrideUrl(Uri.parse(url));
        }
        private boolean overrideUrl(Uri uri) {
            if (isSameOrigin(uri.toString())) return false;         // 自己服务器: 站内跳转
            String sc = uri.getScheme();
            if (sc != null && (sc.equalsIgnoreCase("http") || sc.equalsIgnoreCase("https")) && uri.getUserInfo() == null) {   // 别的站: 交给系统浏览器; intent:/file:/content: 一律不开
                try { startActivity(new Intent(Intent.ACTION_VIEW, uri)); } catch (Exception ignored) {}
            }
            return true;
        }

        @Override
        public void onReceivedHttpAuthRequest(WebView v, HttpAuthHandler handler, String host, String realm) {
            // 只对自家服务器主机给凭据: 页面里第三方图片/CDN 若回 401 也来问, 把 Basic Auth 账号密码送出去就是凭据泄露
            String sh = serverHost();
            if (sh == null || !sh.equalsIgnoreCase(host)) { handler.cancel(); return; }
            if (!originOf(sp.getString("url", DEFAULT_URL)).equals(sp.getString("cred_origin", ""))) { showSettings("服务器(" + host + ")要求登录, 请输入账号密码", handler); return; }   // 换了服务器还没重输账号(showSettings 里会 cancel)
            String u = sp.getString("user", ""), p = sp.getString("pass", "");
            if (!u.isEmpty() && handler.useHttpAuthUsernamePassword()) handler.proceed(u, p);   // true = 这次请求还没试过凭据; 重试后仍被拒就是密码不对
            else if (!u.isEmpty() && authTries < 3) { authTries++; handler.proceed(u, p); }   // 个别 WebView 实现不按规范返回, 兜底再试 3 次
            else showSettings((u.isEmpty() ? "服务器(" + host + ")要求登录" : "账号或密码不对(" + host + "), 请重新输入"), handler);
        }
        // 主框架 401 = 头里带的凭据不对(子资源不算): 直接弹设置
        @Override
        public void onReceivedHttpError(WebView v, WebResourceRequest req, android.webkit.WebResourceResponse resp) {
            if (req.isForMainFrame() && resp != null && resp.getStatusCode() == 401 && isSameOrigin(req.getUrl().toString())) { authTries = 99; showSettings("账号或密码不对, 请重新输入", null); }
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest req, android.webkit.WebResourceError err) {
            if (req.isForMainFrame()) Toast.makeText(MainActivity.this, "无法连接服务器: " + err.getDescription(), Toast.LENGTH_LONG).show();
        }
        @Override
        public void onReceivedError(WebView v, int code, String desc, String failingUrl) {   // API 21-22 的老签名
            if (failingUrl != null && failingUrl.equals(v.getUrl())) Toast.makeText(MainActivity.this, "无法连接服务器: " + desc, Toast.LENGTH_LONG).show();   // 失败地址 = 当前页面地址才算主框架
        }
    }
}
