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
    private int authTries, authBurst; // 兜底重试次数 / 10 秒内自动带凭据的次数(都有上限: 密码错了不能 401 死循环)
    private long lastAuthMs;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("hg", MODE_PRIVATE);
        firstRun = !sp.contains("url");   // 首次使用 = 从没保存过地址(必须在写入默认地址之前判断, 否则永远为假)
        loadBuiltinCreds();
        if (firstRun) sp.edit().putString("url", credUrl != null ? credUrl : DEFAULT_URL).apply();
        // APK 里带了服务器账号 + 这台电视从没配置过: 当作"以前存过"的配置(账号绑定到内置地址的 origin) → 首次设置的框里是填好的, 焦点在「保存」。
        // 已配置过的电视(升级安装)不动它原来的设置
        if (!sp.contains("cred_origin") && !sp.contains("user") && !sp.contains("pass") && !(credUser.isEmpty() && credPass.isEmpty())) {
            sp.edit().putString("user", credUser).putString("pass", credPass).putString("cred_origin", originOf(credUrl != null ? credUrl : DEFAULT_URL)).apply();
        }
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) dbgAct = getWindow().getDecorView();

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

        if (firstRun) {
            // 不能在 onCreate 里直接弹: 此时 Activity 窗口还没拿到焦点, 对话框窗口不会成为焦点窗口 → 遥控器按键全打到后面的 WebView 上(模拟器实测)。
            // 等窗口拿到焦点再弹。首次使用 = 从没保存过地址; 保存过一次以后(哪怕服务器不要账号、用户名留空)就直接加载, 不每次启动都弹
            pendingSettingsMsg = (credUser.isEmpty() && credPass.isEmpty()) ? "首次使用：填服务器地址和登录账号" : "首次使用：服务器地址和账号已经填好，按 OK 保存即进入（要改用遥控器菜单键）";
        } else load();
    }
    private String pendingSettingsMsg;
    // APK 里内置的服务器账号(可选): 打包时从 app/android-tv/local/hg-creds.txt 塞进 assets/hg_creds.txt, 每行 key=value(url / user / pass)。
    // 仓库干净构建没有这个文件 → 全是空, 一切照旧。只在"这台电视从没配置过"时当默认值用: 省得用遥控器输账号密码
    private String credUser = "", credPass = "", credUrl = null;
    private void loadBuiltinCreds() {
        try {
            java.io.InputStream in = getAssets().open("hg_creds.txt");
            try {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(in, "UTF-8"));
                String line;
                while ((line = r.readLine()) != null) {
                    line = line.trim();
                    int eq = line.indexOf('=');
                    if (line.isEmpty() || line.charAt(0) == '#' || eq <= 0) continue;
                    String k = line.substring(0, eq).trim(), v = line.substring(eq + 1);
                    if (k.equals("url")) credUrl = v;
                    else if (k.equals("user")) credUser = v;
                    else if (k.equals("pass")) credPass = v;
                }
            } finally { in.close(); }
        } catch (Exception ignored) {}   // 没有内置文件, 或读不了: 当作没有
    }
    private boolean firstRun;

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
        else {   // 更早版本存的绑定值是 scheme://主机:-1(省略端口时): 地址其实没变 → 迁成现在的规范写法, 否则正确凭据也不发
            String co0 = originOf(url), st0 = sp.getString("cred_origin", "");
            try { Uri u0 = Uri.parse(url); String legacy = u0.getScheme().toLowerCase() + "://" + u0.getHost().toLowerCase() + ":" + u0.getPort();
                if (!st0.isEmpty() && !st0.equals(co0) && st0.equalsIgnoreCase(legacy)) sp.edit().putString("cred_origin", co0).apply(); } catch (Exception ignored) {}
        }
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
    private void setKeepScreen(boolean on) { wantKeep = on; applyKeep(); }   // 页面说"要/不要常亮"
    private void applyKeep() {   // 只在前台且页面要常亮时才给窗口加标志; 切后台只摘标志, 不改页面想要的状态
        if (resumed && wantKeep) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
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
        web.evaluateJavascript("(function(){ if(typeof hgBack==='function') return hgBack() === true; try{ if(window.isCssFs && isCssFs()){ exitCssFs(true); return true; } var m=document.querySelector('#modal'); if(window.closeModal && m && getComputedStyle(m).display!=='none'){ closeModal(); return true; } var p=document.getElementById('dmopt'); if(p && p.style.display!=='none'){ p.style.display='none'; return true; } }catch(e){} return false; })()", new android.webkit.ValueCallback<String>() {   // 新页面走 hgBack; 老页面(没有 hgBack)一次只退一层: 全屏 → 详情 → 弹幕面板, 退到了就算已处理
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
    protected void onPause() { resumed = false; applyKeep(); if (web != null) web.onPause(); super.onPause(); }   // 只摘窗口标志: 视频可能还在后台放, 回来要补上
    @Override
    protected void onResume() { super.onResume(); resumed = true; applyKeep(); if (web != null) web.onResume(); }   // 播放中切出去再回来: 视频还在放, 常亮要补上(不依赖页面再发一次 keep)
    @Override
    protected void onDestroy() {
        if (settingsDlg != null) { try { settingsDlg.dismiss(); } catch (Exception ignored) {} settingsDlg = null; }
        dbgAct = null; dbgIme = null;   // 调试包用的静态引用别攥着旧 Activity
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
        final NavEditText eUrl = new NavEditText(this); eUrl.setHint("服务器地址"); eUrl.setSingleLine(true); eUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); eUrl.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_FULLSCREEN); eUrl.setText(sp.getString("url", DEFAULT_URL)); box.addView(eUrl);   // setSingleLine 必须在 setInputType 前面: 它会把输入类型设的转换(如密码掩码)换掉
        // 用户名框关掉联想(NO_SUGGESTIONS): 联想弹窗会抢走窗口焦点, 遥控器方向键就卡死在输入框里(模拟器实测)
        final NavEditText eUser = new NavEditText(this); eUser.setHint("用户名"); eUser.setSingleLine(true); eUser.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); eUser.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_FULLSCREEN); eUser.setText(sp.getString("user", "")); box.addView(eUser);
        // 三个输入框都带 IME_FLAG_NO_FULLSCREEN: 别让输入法开成全屏编辑页把设置框整个盖掉(手机横屏上的 Gboard 默认就这么干), 键盘只做浮层
        final NavEditText ePass = new NavEditText(this); ePass.setHint("密码"); ePass.setSingleLine(true); ePass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD); ePass.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance()); ePass.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_FULLSCREEN); ePass.setText(sp.getString("pass", "")); box.addView(ePass);   // 以前 setSingleLine 在后把掩码冲掉了: 密码在电视上明文显示
        // 调试包才有的诊断行: 真电视上排查"键盘开着却判断不出来"(正式包 FLAG_DEBUGGABLE 不置位, 这行不存在)。
        // 除了按键时刷新, 还跟着布局刷新(键盘弹出/收起会改布局); setText 会再触发布局, 所以内容没变就不重设, 免得自己转圈
        dbgLet = 0;
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) {
            dbgIme = new TextView(this); dbgIme.setTextSize(11); dbgIme.setTextColor(0xff999999); box.addView(dbgIme);
            dbgIme.setText(NavEditText.dbgText(eUrl));
            dbgIme.getViewTreeObserver().addOnGlobalLayoutListener(new android.view.ViewTreeObserver.OnGlobalLayoutListener() {
                @Override public void onGlobalLayout() { if (dbgIme != null) { String t = NavEditText.dbgText(ePass); if (!t.contentEquals(dbgIme.getText())) dbgIme.setText(t); } }
            });
        } else dbgIme = null;
        AlertDialog dlg = new AlertDialog.Builder(this)
            .setTitle("红果短剧 · 服务器设置")
            .setView(box)
            .setPositiveButton("保存", null)
            .setNegativeButton("取消", new DialogInterface.OnClickListener() {
                @Override public void onClick(DialogInterface d, int w) {
                    if (firstRun) { finish(); return; }   // 从没配置过又点了取消: 没东西可加载, 留着只会是黑屏 → 直接退出
                    if (web.getUrl() == null) load();   // 存过地址(可能没账号): 照常加载(服务器要登录会自己再弹)
                }
            })
            .setCancelable(false)
            .create();
        settingsDlg = dlg;
        // 用户名/密码**各自**记"是不是这次对话框里亲手输的"(保存按钮的监听在后面要用, 所以声明在这里)
        final boolean[] selfEdit = {false};            // 程序自己 setText 时置真: 不算用户输入
        final String[] uEdited = {""}, pEdited = {""};
        dlg.setOnDismissListener(new DialogInterface.OnDismissListener() { @Override public void onDismiss(DialogInterface d) { if (settingsDlg == dlg) settingsDlg = null; dbgIme = null; } });
        dlg.show();
        // 保存: 自己接管按钮(地址解析不出主机就不关对话框); 换了 origin 时账号密码已被清空(见下面的 TextWatcher), 必须重输
        dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View vw) {
                String url = eUrl.getText().toString().trim();
                if (!(url.length() >= 7 && url.substring(0, 7).equalsIgnoreCase("http://")) && !(url.length() >= 8 && url.substring(0, 8).equalsIgnoreCase("https://"))) url = "http://" + url;   // 大小写不敏感, 否则 HTTP://x 会被再拼一层
                if (hostOf(Uri.parse(url)) == null || Uri.parse(url).getUserInfo() != null) { Toast.makeText(MainActivity.this, "服务器地址无效", Toast.LENGTH_SHORT).show(); eUrl.requestFocus(); return; }
                String u = eUser.getText().toString().trim(), p = ePass.getText().toString();
                String co = originOf(url);
                if (!co.equals(sp.getString("cred_origin", "")) && !(uEdited[0].length() > 0 && pEdited[0].length() > 0)) { u = ""; p = ""; }   // 换了服务器: 账号密码必须两项都是这次亲手输的(预填的旧值不带走) → 不保存, 让新服务器自己来要
                sp.edit().putString("url", url).putString("user", u).putString("pass", p).putString("cred_origin", u.isEmpty() ? "" : co).apply();
                web.clearCache(true);
                dlg.dismiss();
                load();
            }
        });
        // 地址改成别的服务器(origin 变了) → 清空预填的账号密码, 免得旧密码被存给新主机。
        // last 必须初始化成"打开对话框时的 origin": 监听器是在 setText 之后才挂的, 初始为 null 会把用户的第一次编辑/整段替换跳过去。
        // 用户名/密码**各自**记"是不是这次对话框里亲手输的": 只改过用户名、密码还是原服务器预填的, 换服务器时密码照样不能带走。
        eUrl.addTextChangedListener(new android.text.TextWatcher() {
            String last = originOf(sp.getString("url", DEFAULT_URL));
            @Override public void beforeTextChanged(CharSequence c, int st, int n, int a) {}
            @Override public void onTextChanged(CharSequence c, int st, int b, int n) {}
            @Override public void afterTextChanged(android.text.Editable e) {
                String t = e.toString().trim(), o = originOf(t.matches("(?i)[a-z]+://.*") ? t : "http://" + t);
                if (o.equals(last)) return;
                last = o;
                if (!o.equals(sp.getString("cred_origin", ""))) {   // 不是原服务器了: 预填的账号密码一律清掉(之前改过哪个都一样), 编辑标记一起清
                    selfEdit[0] = true;
                    try { eUser.setText(""); ePass.setText(""); } finally { selfEdit[0] = false; }
                    uEdited[0] = ""; pEdited[0] = "";
                }
            }
        });
        eUser.addTextChangedListener(typedWatcher(uEdited, selfEdit)); ePass.addTextChangedListener(typedWatcher(pEdited, selfEdit));
        // 换栏的另一条路(软键盘开着时主要靠它): 输入法自己的"下一项/完成"键 → 地址 → 用户名 → 密码 → 保存; 有线键盘的回车同理
        eUrl.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { if (navAdvance(id, e)) { eUser.requestFocus(); return true; } return false; }
        });
        eUser.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { if (navAdvance(id, e)) { ePass.requestFocus(); return true; } return false; }
        });
        ePass.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { if (navAdvance(id, e)) { dlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); return true; } return false; }
        });
        // 首次使用: 焦点落到用户名(软键盘随之弹出); 以后(菜单键)改设置: 焦点到"保存", 不乱弹键盘。
        // 必须排在窗口第一次布局之后: 紧跟 show() 调用时偶尔被对话框的默认焦点(第一个输入框)盖掉(模拟器复现过两种落点)
        final boolean firstUse = sp.getString("user", "").isEmpty();
        dlg.getWindow().getDecorView().post(new Runnable() { @Override public void run() { try { if (firstUse) eUser.requestFocus(); else dlg.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus(); } catch (Exception ignored) {} } });
        // 方向键: 地址 → 用户名 → 密码 → 保存(回到上一个用 ↑), 由 NavEditText 自己的按键监听处理(排在输入法后面: 键盘开着时键盘先挑)
        final View saveBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        eUrl.navDown = eUser; eUser.navUp = eUrl; eUser.navDown = ePass; ePass.navUp = eUser; ePass.navDown = saveBtn;
        // 保存/取消 两个按钮: ↑ 回密码框, ←/→ 互切(系统自带的焦点搜索在这两个按钮之间不可靠: 模拟器实测按 ← 还停在"保存"上, 遥控器就按不到"取消")
        final View cancelBtn = dlg.getButton(AlertDialog.BUTTON_NEGATIVE);
        saveBtn.setOnKeyListener(new View.OnKeyListener() {
            @Override public boolean onKey(View v, int code, KeyEvent e) {
                if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) { if (e.getAction() == KeyEvent.ACTION_UP) v.performClick(); return true; }   // isConfirmKey 是隐藏 API, 自己比   // OK/回车只点自己(系统会把"取消"上的回车转去点"保存")
                if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
                if (code == KeyEvent.KEYCODE_DPAD_UP) return ePass.requestFocus();
                if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) return cancelBtn != null && cancelBtn.requestFocus();
                return false;
            }
        });
        if (cancelBtn != null) cancelBtn.setOnKeyListener(new View.OnKeyListener() {
            @Override public boolean onKey(View v, int code, KeyEvent e) {
                if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) { if (e.getAction() == KeyEvent.ACTION_UP) v.performClick(); return true; }   // isConfirmKey 是隐藏 API, 自己比   // OK/回车只点自己
                if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
                if (code == KeyEvent.KEYCODE_DPAD_UP) return ePass.requestFocus();
                if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) return saveBtn.requestFocus();
                return false;
            }
        });
    }

    // 文本框 watcher: 用户亲手改过(不是程序 setText)就在 flag 里记一笔
    static android.text.TextWatcher typedWatcher(final String[] flag, final boolean[] selfEdit) {
        return new android.text.TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int st, int n, int a) {}
            @Override public void onTextChanged(CharSequence c, int st, int b, int n) { if (!selfEdit[0]) flag[0] = "1"; }
            @Override public void afterTextChanged(android.text.Editable e) {}
        };
    }

    // ---- 输入框的遥控器处理(全部排在输入法后面: 软键盘开着时键盘先挑, 它不要的键才轮到这里) ----
    // 以前是在 dispatchKeyEventPreIme 里抢 ↑/↓: "键盘开着"的判断一旦失灵(老系统只能靠猜), 遥控器的上下就被这里抢走,
    // 屏幕键盘只剩左右能选(真电视实测)。现在不抢了 —— 键盘收着: ↑/↓ 换栏、←/→ 到头换栏、OK 打开键盘;
    // 键盘开着: 输入法没要的 ↑/↓ 和确认键就地吃掉(焦点不跑); 换栏用键盘上的「下一项/完成」, 或先按返回键收起键盘。
    static TextView dbgIme;   // 调试包才有: 设置框底部那行"输入法判断"的实时状态
    static View dbgAct;       // 调试包: Activity 的 decorView(拿它看 Activity 窗口自己的 insets)
    static int dbgLet;        // 调试包: 键盘开着时被输入法放过来的 ↑/↓ 次数
    // 输入法的「下一项/完成」(e==null) 或有线键盘的回车; 遥控器 OK 是 DPAD_CENTER, 不算 —— 它在 NavEditText 里 = 打开键盘
    static boolean navAdvance(int id, KeyEvent e) {
        return (e == null && (id == EditorInfo.IME_ACTION_NEXT || id == EditorInfo.IME_ACTION_DONE))
            || (e != null && e.getAction() == KeyEvent.ACTION_DOWN && e.getKeyCode() != KeyEvent.KEYCODE_DPAD_CENTER);
    }
    static boolean imeOpen(View v) {
        try {
            android.view.WindowInsets wi = v.getRootWindowInsets();
            if (Build.VERSION.SDK_INT >= 30 && wi != null) return wi.isVisible(android.view.WindowInsets.Type.ime());
            if (Build.VERSION.SDK_INT >= 23 && wi != null && wi.getSystemWindowInsetBottom() - wi.getStableInsetBottom() > 150) return true;
            android.graphics.Rect r = new android.graphics.Rect(); v.getWindowVisibleDisplayFrame(r);   // 老系统: 屏幕被键盘占掉一截(满 100dp 才算, 免得把导航栏当成键盘)
            int thresh = Math.max(150, (int) (100 * v.getResources().getDisplayMetrics().density));
            return v.getResources().getDisplayMetrics().heightPixels - r.bottom > thresh;
        } catch (Throwable ex) { return false; }
    }
    static final class NavEditText extends android.widget.EditText implements View.OnKeyListener {
        View navDown, navUp;
        NavEditText(android.content.Context c) { super(c); setOnKeyListener(this); }
        @Override public boolean onKey(View v, int code, KeyEvent e) {
            boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                if (!down || e.getRepeatCount() > 0) return true;   // 抬起和长按的重复事件都吃掉: 不让系统再跳一次
                if (imeOpen(this)) { if (dbgIme != null) { dbgLet++; dbgIme.setText(dbgText(this)); } return true; }   // 键盘开着: 输入法没要的 ↑/↓ 就地吃掉, 焦点留在键盘/本栏
                View t = code == KeyEvent.KEYCODE_DPAD_UP ? navUp : navDown;
                return t == null || t.requestFocus();
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                if (!down) return true;   // 抬起事件吃掉(方向键的动作都在按下时做)
                int len = length(), st = Math.max(getSelectionStart(), 0), en = Math.max(getSelectionEnd(), 0);
                boolean left = code == KeyEvent.KEYCODE_DPAD_LEFT;
                if (imeOpen(this)) {   // 键盘开着时输入法没要的 ←/→: 只在文字里挪光标。不能交回系统 —— 光标到头后系统会做空间导航, 焦点乱跳到别的栏(实测跳回地址栏)
                    if (e.getRepeatCount() == 0) { int pos = (st == en) ? st : (left ? Math.min(st, en) : Math.max(st, en)); setSelection(Math.max(0, Math.min(len, pos + (left ? -1 : 1)))); }
                    return true;
                }
                if (e.getRepeatCount() > 0) return false;   // 长按移光标交给系统
                View t = left ? ((st <= 0 && en <= 0) ? navUp : null) : ((st >= len && en >= len) ? navDown : null);   // 键盘收着: 没到头先移光标(系统默认), 到头再按才换栏
                return t != null && t.requestFocus();
            }
            if (code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER) {
                if (!down) return true;                               // 抬起事件不交给系统: 系统会在抬起时把回车转给下一个控件
                if (code == KeyEvent.KEYCODE_DPAD_CENTER) {   // 遥控器 OK = 打开键盘(以前会直接跳到下一栏, 在密码栏上就是保存)。不依赖"键盘开着"的判断: 已经开着时这就是个空操作
                    if (e.getRepeatCount() == 0) {
                        android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
                        if (imm != null) { v.requestFocus(); imm.showSoftInput(v, 0); }
                    }
                    return true;
                }
                return imeOpen(this);                                 // 键盘开着: 输入法没要的确认键吃掉; 键盘收着的有线键盘回车交给系统(onEditorAction → 下一栏)
            }
            return false;
        }
        @Override public boolean dispatchKeyEventPreIme(KeyEvent e) { if (dbgIme != null) dbgIme.setText(dbgText(this)); return super.dispatchKeyEventPreIme(e); }
        static String dbgText(View v) {
            try {
                android.view.WindowInsets wi = v.getRootWindowInsets();
                android.graphics.Rect r = new android.graphics.Rect(); v.getWindowVisibleDisplayFrame(r);
                String a = "";
                if (dbgAct != null && dbgAct.getRootWindowInsets() != null) {
                    android.view.WindowInsets aw = dbgAct.getRootWindowInsets(); android.graphics.Rect ar = new android.graphics.Rect(); dbgAct.getWindowVisibleDisplayFrame(ar);
                    a = " | Activity: insets底=" + aw.getSystemWindowInsetBottom() + "/" + (Build.VERSION.SDK_INT >= 23 ? String.valueOf(aw.getStableInsetBottom()) : "?") + " 可见区底=" + ar.bottom;
                }
                return "调试: 键盘判断=" + (imeOpen(v) ? "开" : "关") + " | ime可见=" + (Build.VERSION.SDK_INT >= 30 && wi != null ? wi.isVisible(android.view.WindowInsets.Type.ime()) : "?")
                    + " | insets底=" + (wi == null ? "null" : wi.getSystemWindowInsetBottom() + "/" + (Build.VERSION.SDK_INT >= 23 ? String.valueOf(wi.getStableInsetBottom()) : "?"))
                    + " | 可见区底=" + r.bottom + "/" + v.getResources().getDisplayMetrics().heightPixels + " | 触摸=" + v.isInTouchMode() + " | 放过的↑↓=" + dbgLet + a;
            } catch (Throwable ex) { return "调试: " + ex; }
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
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastAuthMs > 10000) authBurst = 0;   // 按"10 秒内的爆发"计数: 页面是单页应用, 看几小时也不会把正常请求累计到上限
            lastAuthMs = now;
            if (!u.isEmpty() && handler.useHttpAuthUsernamePassword() && authBurst < 120) { authBurst++; handler.proceed(u, p); }   // true = 这次请求还没试过凭据(并行的每个子资源各算一次)
            else if (!u.isEmpty() && !handler.useHttpAuthUsernamePassword() && authTries < 1) { authTries++; handler.proceed(u, p); }   // 被拒过: 只兜底再试 1 次(个别 WebView 实现不按规范返回)
            else showSettings((u.isEmpty() ? "服务器(" + host + ")要求登录" : handler.useHttpAuthUsernamePassword() ? "登录验证次数异常(" + host + "), 请重新输入" : "账号或密码不对(" + host + "), 请重新输入"), handler);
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
            // 老签名分不清主框架/子资源: 只提示"自家服务器上的页面地址"失败(路径不像图片/脚本的), 也不用 v.getUrl()(新地址加载失败时它还指着旧页)
            if (failingUrl != null && isSameOrigin(failingUrl) && !failingUrl.matches("(?i).*\\.[a-z0-9]{2,5}(\\?.*)?$")) Toast.makeText(MainActivity.this, "无法连接服务器: " + desc, Toast.LENGTH_LONG).show();
        }
    }
}
