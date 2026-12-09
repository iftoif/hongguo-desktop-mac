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
    private final ArrayList<HttpAuthHandler> pendingAuth = new ArrayList<>();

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
        WebView.setWebContentsDebuggingEnabled(true);   // 自家用: adb forward 后可用 chrome://inspect / CDP 调页面(需要 adb 连到盒子)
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

    private String origin() {
        String u = sp.getString("url", DEFAULT_URL);
        try { Uri uri = Uri.parse(u); return uri.getScheme() + "://" + uri.getAuthority(); } catch (Exception e) { return DEFAULT_URL; }
    }

    private void load() {
        String url = sp.getString("url", DEFAULT_URL);
        String user = sp.getString("user", ""), pass = sp.getString("pass", "");
        if (!user.isEmpty()) {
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

    private void setKeepScreen(boolean on) {
        if (on) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    // ---- 遥控器 Back: 退出全屏 → 关详情页 → 退出 App ----
    @Override
    public void onBackPressed() {
        if (customView != null) { hideCustom(); return; }
        web.evaluateJavascript("typeof isCssFs==='function' && isCssFs()", new android.webkit.ValueCallback<String>() {
            @Override public void onReceiveValue(String v) {
                if ("true".equals(v)) { web.evaluateJavascript("toggleFull()", null); return; }
                web.evaluateJavascript("(function(){var m=document.getElementById('modal');if(m&&m.style.display!=='none'){closeModal();return 1;}return 0;})()", new android.webkit.ValueCallback<String>() {
                    @Override public void onReceiveValue(String v2) { if (!"1".equals(v2)) MainActivity.super.onBackPressed(); }
                });
            }
        });
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        if (code == KeyEvent.KEYCODE_MENU) { showSettings(null, null); return true; }
        return super.onKeyDown(code, e);
    }

    @Override
    protected void onPause() { if (web != null) web.onPause(); super.onPause(); }
    @Override
    protected void onResume() { super.onResume(); if (web != null) web.onResume(); }
    @Override
    protected void onDestroy() { if (web != null) { root.removeView(web); web.destroy(); web = null; } super.onDestroy(); }

    // ---- 服务器设置(地址/账号/密码): 首次启动、菜单键、或服务器要登录时弹 ----
    private void showSettings(String msg, HttpAuthHandler handler) {
        if (handler != null) pendingAuth.add(handler);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        if (msg != null && !msg.isEmpty()) { TextView t = new TextView(this); t.setText(msg); t.setPadding(0, 0, 0, pad); box.addView(t); }
        final NavEditText eUrl = new NavEditText(this); eUrl.setHint("服务器地址"); eUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); eUrl.setImeOptions(EditorInfo.IME_ACTION_NEXT); eUrl.setText(sp.getString("url", DEFAULT_URL)); eUrl.setSingleLine(true); box.addView(eUrl);
        // 用户名框关掉联想(NO_SUGGESTIONS): 联想弹窗会抢走窗口焦点, 遥控器方向键就卡死在输入框里(模拟器实测)
        final NavEditText eUser = new NavEditText(this); eUser.setHint("用户名"); eUser.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); eUser.setImeOptions(EditorInfo.IME_ACTION_NEXT); eUser.setText(sp.getString("user", "")); eUser.setSingleLine(true); box.addView(eUser);
        final NavEditText ePass = new NavEditText(this); ePass.setHint("密码"); ePass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD); ePass.setImeOptions(EditorInfo.IME_ACTION_DONE); ePass.setText(sp.getString("pass", "")); ePass.setSingleLine(true); box.addView(ePass);
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle("红果短剧 · 服务器设置")
            .setView(box)
            .setPositiveButton("保存", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    String url = eUrl.getText().toString().trim();
                    if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://" + url;
                    sp.edit().putString("url", url).putString("user", eUser.getText().toString().trim()).putString("pass", ePass.getText().toString()).apply();
                    String u = eUser.getText().toString().trim(), p = ePass.getText().toString();
                    for (HttpAuthHandler h : pendingAuth) { try { if (u.isEmpty()) h.cancel(); else h.proceed(u, p); } catch (Exception ignored) {} }
                    pendingAuth.clear();
                    web.clearCache(true);
                    load();
                }
            })
            .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    for (HttpAuthHandler h : pendingAuth) { try { h.cancel(); } catch (Exception ignored) {} }
                    pendingAuth.clear();
                    if (web.getUrl() == null) load();   // 首次启动点取消: 服务器可能不需要登录, 照常加载
                }
            })
            .setCancelable(false)
            .create();
        dlg.show();
        // 软键盘打开时方向键会被输入法吃掉(模拟器实测), 所以还要接输入法自己的"下一项/完成"键: 地址 → 用户名 → 密码 → 保存
        eUrl.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { if (id == EditorInfo.IME_ACTION_NEXT || id == EditorInfo.IME_NULL) { eUser.requestFocus(); return true; } return false; }
        });
        eUser.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { if (id == EditorInfo.IME_ACTION_NEXT || id == EditorInfo.IME_NULL) { ePass.requestFocus(); return true; } return false; }
        });
        ePass.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { if (id == EditorInfo.IME_ACTION_DONE || id == EditorInfo.IME_NULL) { dlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); return true; } return false; }
        });
        // 首次使用: 焦点落到用户名(软键盘随之弹出); 以后(菜单键)改设置: 焦点到"保存", 不乱弹键盘
        if (sp.getString("user", "").isEmpty()) eUser.requestFocus(); else dlg.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus();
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
        @Override public boolean dispatchKeyEventPreIme(KeyEvent e) {
            if (e.getAction() == KeyEvent.ACTION_DOWN) {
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
        web.setVisibility(View.VISIBLE);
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
        public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) { v.evaluateJavascript(SHIM, null); }
        @Override
        public void onPageFinished(WebView v, String url) { v.evaluateJavascript(SHIM, null); }

        @Override
        public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest req) {
            String u = req.getUrl().toString();
            if (u.startsWith(origin())) return false;                 // 自己服务器: 站内跳转
            try { startActivity(new Intent(Intent.ACTION_VIEW, req.getUrl())); } catch (Exception ignored) {}   // 别的站: 交给系统浏览器
            return true;
        }

        @Override
        public void onReceivedHttpAuthRequest(WebView v, HttpAuthHandler handler, String host, String realm) {
            String u = sp.getString("user", ""), p = sp.getString("pass", "");
            if (!u.isEmpty() && !p.isEmpty()) handler.proceed(u, p);
            else showSettings("服务器(" + host + ")要求登录", handler);
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest req, android.webkit.WebResourceError err) {
            if (req.isForMainFrame()) Toast.makeText(MainActivity.this, "无法连接服务器: " + err.getDescription(), Toast.LENGTH_LONG).show();
        }
    }
}
