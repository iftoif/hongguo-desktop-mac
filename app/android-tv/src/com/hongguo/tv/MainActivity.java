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
    private volatile WebView web;   // 网页里的输入框在输入法线程上调 isImeOpen(), 会读它
    private View customView;
    private android.graphics.Bitmap posterBmp;   // 给内核要"默认视频海报"时用的透明 1x1 位图
    private WebChromeClient.CustomViewCallback customCb;
    private SharedPreferences sp;
    private boolean inFs;
    private AlertDialog settingsDlg;   // 只允许一个设置对话框(并发 401 以前会叠好几个)
    private boolean backPending;       // 返回键的 JS 判断在途: 连按两下不重复处理
    private int authTries, authBurst; // 兜底重试次数 / 10 秒内自动带凭据的次数(都有上限: 密码错了不能 401 死循环)
    private long lastAuthMs;
    private boolean authRejected;      // 服务器刚拒绝过账号密码: 在设置框里按「取消/返回」要去说明页, 不能再 load()(重载 → 又 401 → 又弹框, 像返回键失灵)
    private boolean loadErr;           // 这次加载主框架出过错(连不上/HTTP >=400): onPageFinished 不许把说明页收起来
    private int webCrashes; private long webCrashMs;   // 页面内核进程崩溃计数(1 分钟内超过 3 次就不再自动重载)
    private int backSeq;               // 每按一次返回键 +1: 回调只认最新那一次(超时兜底之后才回来的旧回调不许再退出 App)
    private boolean hungBack; private long hungAt;   // 返回键超时过一次(页面没回话): 提示「再按一次」才退出, 不直接退
    private boolean needReload;        // 在后台时页面内核被回收了: 不在后台重载, 回到前台再加载
    private LinearLayout errView;      // 连不上服务器时的说明页(盖在 WebView 上)
    private TextView errText; private android.widget.Button errBtnOk, errBtnSet; private int errOk;
    // 返回键的兜底: 页面内核卡住不回话(用户反馈「画面定格、声音还在、返回没反应」最像这种)时 evaluateJavascript 的回调永远不来,
    // 以前 backPending 会一直是 true, 之后每次返回键都被吞掉。等够了就按「页面没处理」退出 App
    private final Runnable backTimeout = new Runnable() { @Override public void run() {
        if (!backPending) return;
        backPending = false; backSeq++;
        if (isFinishing() || isDestroyed()) return;
        // 第一次超时不直接退: 页面可能只是刚从后台回来还没缓过来(它其实处理了, 只是回话慢、序号对不上被丢了), 直接退就误退了。
        // 提示再按一次; 再按一次还是没回话才退
        if (!hungBack) { hungBack = true; hungAt = android.os.SystemClock.elapsedRealtime(); Toast.makeText(MainActivity.this, "页面没有反应: 再按一次返回键退出", Toast.LENGTH_LONG).show(); return; }
        exitApp();
    } };
    private void exitApp() {   // 退出 = 真退出。Android 12 起(目标版本 34)根页面上的 super.onBackPressed() 只是把任务挪到后台: 模拟器实测 Activity 只是 STOPPED、
        // 页面内核还活着(卡死的页面回来还是卡死的), 网页/解码器/媒体会话都还占着。finishAndRemoveTask 把这些一起收掉
        if (isFinishing() || isDestroyed()) return;
        hungBack = false; backPending = false; backSeq++;
        try { root.removeCallbacks(backTimeout); root.removeCallbacks(backCheck); root.removeCallbacks(loadTimeout); root.removeCallbacks(keepOff); } catch (Exception ignored) {}
        finishAndRemoveTask();
    }
    // 加载超时: 连一个不通的地址时 WebView 默认黑屏等 1~2 分钟才出错页, 电视上看着像死机
    private final Runnable loadTimeout = new Runnable() { @Override public void run() {
        if (isFinishing() || isDestroyed()) return;
        showError("服务器 15 秒内没有响应: " + sp.getString("url", DEFAULT_URL) + "\n确认电视和服务器在同一个网络、服务器已经开机;\n地址变了就进「服务器设置」改", 0);
    } };
    // 常亮标志晚 5 秒再摘: 连播换集那一下页面是 keep(false) → keep(true) 只隔几十毫秒, 标志不落下去, 电视不会趁这个空档弹屏保
    private final Runnable keepOff = new Runnable() { @Override public void run() { getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); } };

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        sp = getSharedPreferences("hg", MODE_PRIVATE);
        firstRun = !sp.contains("url");   // 首次使用 = 从没保存过地址(必须在写入默认地址之前判断, 否则永远为假)
        loadBuiltinCreds();
        // 首次使用的地址只是设置框里的预填值, 点了「保存」才写进 prefs(以前这里就先写, 点「取消」也等于保存, 下次启动不再问)
        // APK 里带了服务器账号 + 这台电视从没配置过: 当作"以前存过"的配置(账号绑定到内置地址的 origin) → 首次设置的框里是填好的, 焦点在「保存」。
        // 已配置过的电视(升级安装)不动它原来的设置
        if (!sp.contains("cred_origin") && !sp.contains("user") && !sp.contains("pass") && !(credUser.isEmpty() && credPass.isEmpty())) {
            sp.edit().putString("user", credUser).putString("pass", credPass).putString("cred_origin", originOf(credUrl != null ? credUrl : DEFAULT_URL)).apply();
        }
        if ((getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0) dbgAct = getWindow().getDecorView();

        root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);
        setContentView(root);
        createWeb();
        ensureMediaSession();

        if (firstRun) {
            // 不能在 onCreate 里直接弹: 此时 Activity 窗口还没拿到焦点, 对话框窗口不会成为焦点窗口 → 遥控器按键全打到后面的 WebView 上(模拟器实测)。
            // 等窗口拿到焦点再弹。首次使用 = 从没保存过地址; 保存过一次以后(哪怕服务器不要账号、用户名留空)就直接加载, 不每次启动都弹
            pendingSettingsMsg = (credUser.isEmpty() && credPass.isEmpty()) ? "首次使用：填服务器地址和登录账号" : "首次使用：服务器地址和账号已经填好，按 OK 保存即进入（要改用遥控器菜单键）";
        } else load();
    }
    // WebView 的建立单独成方法: 页面内核进程没了(onRenderProcessGone)时要把死掉的那个拆掉重建
    private void createWeb() {
        web = new WebView(this);
        root.addView(web, 0, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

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
        // 页面里的「⬇️ 另存为」等下载: WebView 自己不会下载, 不接的话按 OK 没有任何反应
        web.setDownloadListener(new android.webkit.DownloadListener() {
            @Override public void onDownloadStart(String url, String ua, String cd, String mime, long len) { Toast.makeText(MainActivity.this, "电视上不能保存文件(请在电脑上下载)", Toast.LENGTH_SHORT).show(); }
        });
        buildErrView();
        setImmersive();
    }

    // 连不上服务器时的说明页: 以前只有一条 3 秒的提示 + 系统的英文白页(电视上看着像死机)。盖在 WebView 上, OK = 重试/服务器设置, ← → 切按钮, 返回 = 退出 App
    // okAction: 0 = 左边按钮是「重试」(重新加载); 1 = 左边按钮是「服务器设置」(账号密码被拒时)
    private void buildErrView() {
        if (errView != null) { root.removeView(errView); errView = null; }
        final float den = getResources().getDisplayMetrics().density;
        errView = new LinearLayout(this);
        errView.setOrientation(LinearLayout.VERTICAL);
        errView.setGravity(Gravity.CENTER);
        errView.setBackgroundColor(Color.BLACK);
        errView.setPadding((int)(28 * den), (int)(28 * den), (int)(28 * den), (int)(28 * den));
        errText = new TextView(this); errText.setTextColor(0xffe0e0e0); errText.setTextSize(17); errText.setLineSpacing(0f, 1.3f); errText.setGravity(Gravity.CENTER);
        errView.addView(errText);
        LinearLayout row = new LinearLayout(this); row.setOrientation(LinearLayout.HORIZONTAL); row.setGravity(Gravity.CENTER);
        row.setPadding(0, (int)(18 * den), 0, 0);
        errBtnOk = new android.widget.Button(this); errBtnSet = new android.widget.Button(this);
        errBtnOk.setTextSize(15); errBtnSet.setTextSize(15);
        errBtnOk.setText("重试"); errBtnSet.setText("服务器设置");
        row.addView(errBtnOk, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        row.addView(errBtnSet, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        errView.addView(row);
        errBtnOk.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { if (errOk == 1) { loadErr = true; showSettings(null, null); } else { hideError(); load(); } } });   // 去设置时说明页先留着(点「取消」还能回到它; 以前先收起, 背后是空白页)
        errBtnSet.setOnClickListener(new View.OnClickListener() { @Override public void onClick(View v) { showSettings(null, null); } });
        // 两个按钮的遥控器键同设置框: 确认键只点自己(系统会把按钮上的确认键转给下一个控件), ← → 互切
        errBtnOk.setOnKeyListener(errKeys(errBtnSet)); errBtnSet.setOnKeyListener(errKeys(errBtnOk));
        root.addView(errView, new FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));
        errView.setVisibility(View.GONE);
    }
    // 确认键只点自己, 而且「这个按钮自己见过按下」才认抬起: 焦点刚挪到按钮上的那一瞬间, 别处那次按下的抬起会跟过来 → 白点一下(说明页刚弹出来就自己点了重试)
    private static final class ConfirmUp {
        boolean armed;
        boolean key(View v, int code, KeyEvent e) {
            if (!isConfirmKey(code)) return false;
            if (e.getAction() == KeyEvent.ACTION_DOWN) armed = true;
            else if (e.getAction() == KeyEvent.ACTION_UP) { if (armed) { armed = false; v.performClick(); } }
            return true;
        }
    }
    private View.OnKeyListener errKeys(final View other) {
        return new View.OnKeyListener() {
            final ConfirmUp cu = new ConfirmUp();
            @Override public boolean onKey(View v, int code, KeyEvent e) {
                if (isConfirmKey(code)) return cu.key(v, code, e);
                if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
                if ((code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) && other != null && other.getVisibility() == View.VISIBLE) return other.requestFocus();
                return false;
            }
        };
    }
    private void showError(String msg, int okAction) {
        errOk = okAction;
        try { root.removeCallbacks(loadTimeout); } catch (Exception ignored) {}   // 已经给出具体原因(连不上/HTTP 错误): 别让 15 秒超时再叠一层通用说明
        if (errText == null || errView == null) return;
        errText.setText(msg);
        errBtnOk.setText(okAction == 1 ? "服务器设置" : "重试");
        errBtnSet.setVisibility(okAction == 1 ? View.GONE : View.VISIBLE);
        errView.setVisibility(View.VISIBLE);
        errView.post(new Runnable() { @Override public void run() { if (errView != null && errView.getVisibility() == View.VISIBLE) errBtnOk.requestFocus(); } });
    }
    private void hideError() { if (errView != null) errView.setVisibility(View.GONE); }
    // 页面内核进程崩了/被系统回收: 拆掉旧 WebView 重建重载。不接这个回调的话系统会把整个 App 一起杀掉退回桌面
    private boolean recreateWeb(WebView dead, String why) {
        if (dead != web) return true;
        if (isFinishing() || isDestroyed()) return true;
        backPending = false; backSeq++; hungBack = false; pageBackFrom = null; root.removeCallbacks(backTimeout); root.removeCallbacks(backCheck); root.removeCallbacks(loadTimeout);
        hideCustom(); inFs = false; setKeepScreen(false); setMediaPlaying(false);   // 常亮标志/媒体会话状态一起复位(以前只清了变量, 窗口上的标志还在)
        try { dead.setWebChromeClient(null); dead.setWebViewClient(new WebViewClient()); dead.removeJavascriptInterface("HGAndroid"); } catch (Exception ignored) {}
        try { dead.stopLoading(); } catch (Exception ignored) {}
        try { root.removeView(dead); } catch (Exception ignored) {}   // 各自单独 try: 前面哪一步在死掉的内核上抛了, 也不影响「从界面上摘掉 + 销毁」(漏了的话死掉的 WebView 会盖在新建的上面)
        try { dead.destroy(); } catch (Exception ignored) {}
        web = null;
        long now = android.os.SystemClock.elapsedRealtime();
        webCrashes = (now - webCrashMs < 60000) ? webCrashes + 1 : 1; webCrashMs = now;
        Log.e(TAG, "[web] 页面内核进程没了, 第 " + webCrashes + " 次重建");
        createWeb();   // 新的 WebView 一定要建出来: 后面「重试/保存」都要用它(以前崩溃次数超限时 web 留成 null, 一点重试就空指针闪退)
        if (webCrashes > 3) { showError(why + "(短时间内连续崩溃, 已停止自动重载)", 0); return true; }
        if (!resumed) { needReload = true; dlog("后台时内核没了: 回到前台再重载"); return true; }   // 电视在桌面/待机时内核被系统回收: 不在后台加载页面、不弹提示(以前回到前台会看见莫名其妙的提示, 后台还把页面加载了), 回到前台再重载
        Toast.makeText(this, why, Toast.LENGTH_SHORT).show();
        if (firstRun || (settingsDlg != null && settingsDlg.isShowing())) return true;   // 还没配置过(设置框等着点保存): 不替用户加载
        load();
        return true;
    }
    // 自己的媒体会话(API 21+): 没有它, 遥控器/蓝牙遥控的播放、暂停、快进、上一集下一集这些键到不了 App
    // (系统把媒体键发给"当前该管的媒体会话": 有会话就发给会话, 我们的会话优先; 没有会话时有的系统直接吞掉)。不申请音频焦点、不设曲目信息, 只用来收键
    private android.media.session.MediaSession ms;
    private void ensureMediaSession() {
        if (ms != null || android.os.Build.VERSION.SDK_INT < 21) return;
        try {
            ms = new android.media.session.MediaSession(this, "hongguo");
            ms.setCallback(new android.media.session.MediaSession.Callback() {
                @Override public boolean onMediaButtonEvent(Intent ie) {
                    try {
                        KeyEvent e = ie == null ? null : ie.getParcelableExtra(Intent.EXTRA_KEY_EVENT);
                        if (e == null || e.getAction() != KeyEvent.ACTION_DOWN || !isMediaKey(e.getKeyCode())) return false;   // 不是媒体键: 交回系统
                        if (e.getRepeatCount() != 0) return true;   // 长按的重复: 认下, 不重复转发
                        return mediaKey(e.getKeyCode());   // 转给页面了才认下; 没转(不在前台/正开着设置框)就交回系统, 不吞
                    } catch (Throwable ignored) { return false; }
                }
                @Override public void onStop() { mediaKey(KeyEvent.KEYCODE_MEDIA_STOP); }
                @Override public void onPlay() { mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY); }
                @Override public void onPause() { mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE); }
                @Override public void onSkipToNext() { mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT); }
                @Override public void onSkipToPrevious() { mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS); }
                @Override public void onFastForward() { mediaKey(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD); }
                @Override public void onRewind() { mediaKey(KeyEvent.KEYCODE_MEDIA_REWIND); }
            }, null);
            // Android 8 以前要这两个标志才收得到媒体键(8 起默认就收, 设了也无害)
            try { ms.setFlags(android.media.session.MediaSession.FLAG_HANDLES_MEDIA_BUTTONS | android.media.session.MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS); } catch (Throwable ignored) {}
            // 这里不激活: 会话只在 App 在前台时激活(见 onResume/onPause)。以前一启动就激活、直到退出才释放 → 按了 HOME 回电视桌面, 别的 App 按播放键还会被这里抢走, 甚至在后台起播
            setMediaPlaying(false);
        } catch (Throwable ignored) { ms = null; }
    }
    // 页面说"现在在放 / 停了": 系统优先把媒体键发给正在播放的会话; 没人播放时发给最近管过媒体键的会话
    private void setMediaPlaying(boolean playing) {
        if (ms == null) return;
        try {
            ms.setPlaybackState(new android.media.session.PlaybackState.Builder()
                .setState(playing ? android.media.session.PlaybackState.STATE_PLAYING : android.media.session.PlaybackState.STATE_PAUSED,
                          android.media.session.PlaybackState.PLAYBACK_POSITION_UNKNOWN, playing ? 1f : 0f)
                .setActions(android.media.session.PlaybackState.ACTION_PLAY | android.media.session.PlaybackState.ACTION_PAUSE
                    | android.media.session.PlaybackState.ACTION_PLAY_PAUSE | android.media.session.PlaybackState.ACTION_FAST_FORWARD
                    | android.media.session.PlaybackState.ACTION_REWIND | android.media.session.PlaybackState.ACTION_SKIP_TO_NEXT
                    | android.media.session.PlaybackState.ACTION_SKIP_TO_PREVIOUS)
                .build());
        } catch (Throwable ignored) {}
    }
    private boolean msActive;
    private void setMediaActive(boolean on) {   // 只在前台激活: 退到桌面/待机就停用, 媒体键还给别的 App; 回到前台再激活(播放状态还是页面最后一次报的)
        if (ms == null || on == msActive) return;
        try { ms.setActive(on); msActive = on; } catch (Throwable ignored) {}
    }
    static boolean isConfirmKey(int code) { return code == KeyEvent.KEYCODE_DPAD_CENTER || code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER || code == KeyEvent.KEYCODE_BUTTON_A; }   // 手柄的 A 键也是「OK」; isConfirmKey 是隐藏 API, 自己比
    static boolean isMediaKey(int code) { return code == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE || code == KeyEvent.KEYCODE_MEDIA_PLAY || code == KeyEvent.KEYCODE_MEDIA_PAUSE || code == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD || code == KeyEvent.KEYCODE_MEDIA_REWIND || code == KeyEvent.KEYCODE_MEDIA_NEXT || code == KeyEvent.KEYCODE_MEDIA_PREVIOUS || code == KeyEvent.KEYCODE_MEDIA_STOP; }
    private long lastMediaMs; private int lastMediaCode;
    private boolean mediaKey(int code) {   // 返回 true = 已经转给页面了(这个键认下); false = 没转, 交回系统
        if (!resumed || (settingsDlg != null && settingsDlg.isShowing())) return false;   // 不在前台(按过 HOME)/正开着设置框: 不处理, 也不吞
        if (web == null || isFinishing() || isDestroyed()) return false;
        long n = android.os.SystemClock.elapsedRealtime();
        if (n - lastMediaMs < 250 && code == lastMediaCode) return true;   // 同一下按键既到了会话又到了 onKeyDown(个别系统会两边都发): 只认一次。只挡「同一个键」: 连按两下「下一集」不能被当成重复
        lastMediaMs = n; lastMediaCode = code;
        web.evaluateJavascript("(function(){ try{ if(window.hgMedia) hgMedia(" + code + "); }catch(e){} })()", null);
        return true;
    }
    private String initUrl() { return firstRun ? (credUrl != null ? credUrl : DEFAULT_URL) : sp.getString("url", DEFAULT_URL); }
    // 设置框的「取消」和返回键共用
    private void cancelSettings() {
        if (firstRun) { finish(); return; }   // 从没配置过又点了取消: 没东西可加载, 留着只会是黑屏 → 直接退出
        if (web == null) return;
        if (authRejected) { authRejected = false; showError("服务器要求登录, 账号或密码不对。\n按 OK 重新输入账号密码", 1); return; }
        String u = web.getUrl();
        if (u == null || u.startsWith("about:") || u.startsWith("data:")) showError("还没有连上服务器。\n按 OK 重试, 或进「服务器设置」检查地址", 0);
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
                boolean first = true;
                while ((line = r.readLine()) != null) {
                    if (first && line.startsWith("\uFEFF")) line = line.substring(1);   // 记事本存的 UTF-8 会带 BOM
                    first = false;
                    String raw = line;
                    line = raw.trim();
                    int eq = line.indexOf('=');
                    if (line.isEmpty() || line.charAt(0) == '#' || eq <= 0) continue;
                    String k = line.substring(0, eq).trim();
                    int eqRaw = raw.indexOf('=') + 1;
                    String v = line.substring(eq + 1).trim(), vRaw = raw.substring(eqRaw);   // 地址/用户名去首尾空白; 密码保留(只去了行尾换行)
                    if (k.equals("url")) credUrl = v;
                    else if (k.equals("user")) credUser = v;
                    else if (k.equals("pass")) credPass = vRaw;
                }
                if (credUrl != null && !(credUrl.startsWith("http://") || credUrl.startsWith("https://"))) credUrl = null;   // 没写协议/空值: 当作没配
            } finally { in.close(); }
        } catch (Exception ignored) {}   // 没有内置文件, 或读不了: 当作没有
        if (credUrl != null && credUrl.isEmpty()) credUrl = null;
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
    private static String noFrag(String u) { if (u == null) return ""; int i = u.indexOf('#'); return i >= 0 ? u.substring(0, i) : u; }   // 去掉 #后面的部分
    private String serverHost() { try { return Uri.parse(sp.getString("url", DEFAULT_URL)).getHost(); } catch (Exception e) { return null; } }
    // 凭据绑定到 origin: 用户只改地址不重输账号时, 旧密码不能跟着 Authorization 头发给新主机
    private static String originOf(String url) {
        try { Uri u = Uri.parse(url); String h = hostOf(u); if (h == null || u.getScheme() == null) return ""; return u.getScheme().toLowerCase() + "://" + h.toLowerCase() + ":" + effectivePort(u); } catch (Exception e) { return ""; }
    }

    private void load() {
        if (root == null) return;
        if (web == null) createWeb();   // 兜底: WebView 没了就重建, 不让调用方空指针
        String url = sp.getString("url", DEFAULT_URL);
        String user = sp.getString("user", ""), pass = sp.getString("pass", "");
        authTries = 0; authBurst = 0; lastAuthMs = 0; authRejected = false;
        hideError(); loadErr = false;
        try { root.removeCallbacks(loadTimeout); root.postDelayed(loadTimeout, 15000); } catch (Exception ignored) {}   // 从发起加载起计时: 连不通时 onPageStarted 根本不来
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

    private boolean immersive;   // 窗口已经贴边(沉浸)了: 重复设置没必要 —— 进全屏那一下同时做的事越少越好
    private void applyImmersive() { if (immersive) return; setImmersive(); }
    @Override
    public void onConfigurationChanged(android.content.res.Configuration c) { super.onConfigurationChanged(c); immersive = false; applyImmersive(); }   // HDMI 换分辨率 / 进出 HDR(清单里 configChanges 接住了, Activity 不重建): 系统栏可能又冒出来 → 重新贴边
    private void setImmersive() {
        immersive = true;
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

    // 冷启动后偶发(模拟器 API 31 上按出来好几次): 窗口明明有焦点, 整个视图树里却没人持有焦点(adb 看是 findFocus=null) ——
    // 遥控器第一下按键被系统拿去恢复焦点, 用户白按一下(网页里刚设好的焦点也会被重置到第一个可聚焦元素)。
    // 补两道: 窗口拿到焦点时 WebView 没焦点就给它; 按键来了还没焦点就先补上, 这一下照常交给网页。说明页/设置框/全屏自定义视图在前时不抢
    private boolean plainWebForeground() { return web != null && customView == null && (errView == null || errView.getVisibility() != View.VISIBLE) && (settingsDlg == null || !settingsDlg.isShowing()); }
    // 有的电视(索尼 KD-55X9500G 实测)的输入法一见输入框拿到焦点就自己弹出来, 弹出来就把方向键全吃了: 遥控器像卡死在输入框里。
    // 约定是「输入框上按 OK 才弹键盘」(网页调 showIme) → 方向键按下前键盘没开、挪完却开了, 就收回去。
    // 按了确认键 = 真要键盘: 立刻取消。连着按方向键时 900 毫秒的窗口顺延, 免得第二次按下时键盘已经弹出来、被当成"本来就开着"
    private Runnable imeAfterNav;
    private long imeSuppressUntil;
    private static boolean isNavKey(int c) { return c == KeyEvent.KEYCODE_DPAD_UP || c == KeyEvent.KEYCODE_DPAD_DOWN || c == KeyEvent.KEYCODE_DPAD_LEFT || c == KeyEvent.KEYCODE_DPAD_RIGHT; }
    private void imeNavGuard(KeyEvent e) {
        if (e.getAction() != KeyEvent.ACTION_DOWN || e.getRepeatCount() != 0) return;
        if (isConfirmKey(e.getKeyCode())) {   // 输入框上按 OK = 真要键盘
            imeSuppressUntil = 0;
            if (imeAfterNav != null) { root.removeCallbacks(imeAfterNav); imeAfterNav = null; }
            return;
        }
        if (!isNavKey(e.getKeyCode()) || !plainWebForeground()) return;
        long now = android.os.SystemClock.uptimeMillis();
        if (imeOpen(web) && now >= imeSuppressUntil) return;   // 键盘本来就开着(用户正在打字, 方向键归输入法)
        imeSuppressUntil = now + 900;
        if (imeAfterNav != null) root.removeCallbacks(imeAfterNav);
        imeAfterNav = new Runnable() { @Override public void run() {
            imeAfterNav = null;
            if (web == null || settingsDlg != null) return;
            long t = android.os.SystemClock.uptimeMillis();
            if (t >= imeSuppressUntil || !plainWebForeground()) return;
            if (imeOpen(web)) {
                dlog("方向键把焦点挪进输入框, 输入法自己弹了: 收回去");
                try { android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE); if (imm != null) imm.hideSoftInputFromWindow(web.getWindowToken(), 0); } catch (Throwable ignored) {}
                return;
            }
            imeAfterNav = this; root.postDelayed(this, 300);   // 键盘还没弹出来: 900 毫秒内每 300 毫秒再看一眼(有的机器输入法弹出慢, 只看一次会漏)
        } };
        root.postDelayed(imeAfterNav, 250);
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        if (plainWebForeground() && !web.hasFocus()) { dlog("按键来了 WebView 却没焦点: 补焦点 " + e.getKeyCode()); web.requestFocus(); }
        // 个别遥控器/空中鼠标的「退出」键发的是 ESC: 和返回键走同一条路(页面先处理: 退全屏 / 关详情, 根页面才退出)。
        // 必须在交给网页之前截(上游 hongguo-tv 也是这么做的): 网页自己也接 ESC 退全屏, 放给网页会时准时不准地一下退两级(模拟器上两种结果都出现过)
        if (e.getKeyCode() == KeyEvent.KEYCODE_ESCAPE) { if (e.getAction() == KeyEvent.ACTION_DOWN && e.getRepeatCount() == 0) onBackPressed(); return true; }
        imeNavGuard(e);
        return super.dispatchKeyEvent(e);
    }
    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            if (plainWebForeground() && !web.hasFocus()) { dlog("窗口拿到焦点但 WebView 没焦点: 补焦点"); web.requestFocus(); }
            immersive = false; applyImmersive();   // 从别的 App 回来(那边可能让系统栏显示过): 重新贴边
            if (pendingSettingsMsg != null) { final String m = pendingSettingsMsg; pendingSettingsMsg = null; root.post(new Runnable() { @Override public void run() { showSettings(m, null); } }); }   // 等这一帧布局完再弹
        }
    }

    private boolean resumed = false, wantKeep = false;   // wantKeep: 页面想要的常亮状态; 不在前台时只记不设, 回到前台再套
    private void setKeepScreen(boolean on) { wantKeep = on; applyKeep(); }   // 页面说"要/不要常亮"
    private void applyKeep() {   // 只在前台且页面要常亮时才给窗口加标志; 切后台只摘标志, 不改页面想要的状态
        root.removeCallbacks(keepOff);
        if (resumed && wantKeep) getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else if (!resumed) getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else root.postDelayed(keepOff, 5000);   // 在前台但页面说不用了: 晚 5 秒再摘(连播换集 false→true 只隔几十毫秒, 标志不落下去)
    }

    // ---- 遥控器 Back: 退出全屏 → 关详情页 → 退出 App ----
    @Override
    public void onBackPressed() {
        if (customView != null) { hideCustom(); return; }
        if (errView != null && errView.getVisibility() == View.VISIBLE) { exitApp(); return; }   // 说明页上按返回 = 退出 App
        if (web == null || backPending || isFinishing() || isDestroyed()) return;
        if (hungBack && android.os.SystemClock.elapsedRealtime() - hungAt > 5000) hungBack = false;   // 提示完过了 5 秒才又按: 重新算
        backPending = true;
        final int seq = ++backSeq;
        root.removeCallbacks(backTimeout);
        root.postDelayed(backTimeout, hungBack ? 1200 : 2500);   // 页面内核卡住不回话: 2.5 秒后先提示「再按一次」; 已经提示过(确认卡死)的 1.2 秒就退
        // 页面统一入口 hgBack(): 全屏 → 弹幕设置面板 → 详情页, 逐级退; 没有可退的再让系统退(退出 App)
        // 老版本页面没有 hgBack: 退回"退 CSS 全屏 + 关详情"的老接口, 都没有再让系统退
        web.evaluateJavascript("(function(){ if(typeof hgBack==='function') return hgBack() === true; try{ if(window.isCssFs && isCssFs()){ exitCssFs(true); return true; } var m=document.querySelector('#modal'); if(window.closeModal && m && getComputedStyle(m).display!=='none'){ closeModal(); return true; } var p=document.getElementById('dmopt'); if(p && p.style.display!=='none'){ p.style.display='none'; return true; } }catch(e){} return false; })()", new android.webkit.ValueCallback<String>() {   // 新页面走 hgBack; 老页面(没有 hgBack)一次只退一层: 全屏 → 详情 → 弹幕面板, 退到了就算已处理
            @Override public void onReceiveValue(String handled) {
                dlog("back 回调 handled=" + handled + " seq=" + seq + "/" + backSeq);
                if (seq != backSeq) { hungBack = false; return; }   // 已经超时兜底过(或不是最新这次按键): 旧结果作废(页面回话了 = 没卡死, 下次超时重新先提示)
                root.removeCallbacks(backTimeout);
                backPending = false; hungBack = false;
                if ("true".equals(handled) || isFinishing() || isDestroyed()) return;
                if (goPageBack()) return;   // 页面导航去了同服务器的别的路径: 返回 = 回上一页(正常用 /ui 走不到这里)
                exitApp();
            }
        });
    }
    // 页面导航去了同服务器的别的地址(正常用 /ui 走不到): 返回 = 回上一页
    // 坑(模拟器 WebView 91 实测): 前进后退列表里明明有上一条(idx=1), canGoBack() 却回 false, goBack() 也原地不动; 网页里的 history.back() 才回得去。
    // 所以: canGoBack() 靠得住就用它, 否则让网页 history.back(); 2.5 秒内地址没变(没回动)就按「回不动」退出 App, 不让返回键卡死
    private String pageBackFrom = null;
    private final Runnable backCheck = new Runnable() { @Override public void run() {
        final String u = web == null ? null : web.getUrl();
        boolean moved = pageBackFrom == null || u == null || !u.equals(pageBackFrom);
        pageBackFrom = null; backPending = false; hungBack = false;
        dlog("backCheck url=" + (u == null ? "null" : "…") + " moved=" + moved);
        if (!moved) exitApp();   // 回不动: 退出
    } };
    private boolean goPageBack() {
        try {
            final WebView w = web; if (w == null) return false;
            android.webkit.WebBackForwardList h = w.copyBackForwardList();
            final int idx = h.getCurrentIndex();
            String cur = w.getUrl(), want = sp.getString("url", DEFAULT_URL), o = originOf(want);
            dlog("goPageBack canGoBack=" + w.canGoBack() + " idx=" + idx + " n=" + h.getSize() + " sameOrigin=" + isSameOrigin(cur) + " samePage=" + noFrag(String.valueOf(cur)).equals(noFrag(want)));
            if (idx <= 0 || cur == null || o.isEmpty() || !isSameOrigin(cur) || noFrag(cur).equals(noFrag(want))) return false;   // 不在自家服务器上 / 重载(保存设置后 load)留下的同地址历史不算: 该退出就退出。以前用 startsWith("http://主机:端口") 比: 后面接别的域名也算同源
            pageBackFrom = cur; backPending = true;
            root.removeCallbacks(backCheck); root.postDelayed(backCheck, 2500);
            if (w.canGoBack()) w.goBack(); else web.evaluateJavascript("history.back()", null);
            return true;
        } catch (Exception e) { pageBackFrom = null; backPending = false; return false; }
    }

    @Override
    public boolean onKeyDown(int code, KeyEvent e) {
        // 很多电视遥控器(索尼等)没有菜单键: 设置/帮助键也认; 页面「账号」页里还有「电视设置」按钮(HGAndroid.openSettings)
        if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_SETTINGS || code == KeyEvent.KEYCODE_HELP) { showSettings(null, null); return true; }
        if (isMediaKey(code)) { dlog("onKeyDown media " + code + " repeat=" + e.getRepeatCount()); if (e.getRepeatCount() == 0 && !mediaKey(code)) return super.onKeyDown(code, e); return true; }   // 播放/暂停/快进/快退/上一集下一集: WebView 自己不处理, 转给页面
        return super.onKeyDown(code, e);
    }

    @Override
    protected void onPause() { resumed = false; applyKeep(); setMediaActive(false); if (web != null) web.onPause(); super.onPause(); }   // 不在前台: 媒体会话停用, 遥控器媒体键还给别的 App   // 切后台只摘窗口标志
    @Override
    protected void onResume() { super.onResume(); resumed = true; applyKeep(); setMediaActive(true); if (web != null) web.onResume(); if (needReload) { needReload = false; dlog("回前台: 补重载"); load(); } }   // 在后台时内核被回收过的: 现在重载   // 切出去再回来: 常亮要补上(不依赖页面再发一次 keep)
    @Override
    protected void onStop() {
        // 按 HOME / 电视待机 → 切到后台: 把正在放的视频暂停。以前声音会在电视桌面上继续响, 还会自己一集集连播下去。
        // 页面收到 pause 会顺手存进度; 回到 App 后按 OK 继续。只在 onStop 做(onPause 也会被系统弹窗触发)
        if (web != null && !isFinishing() && !isDestroyed()) web.evaluateJavascript("(function(){ try{ var v=document.getElementById('hgv'); if(v && !v.paused) v.pause(); }catch(e){} })()", null);
        backPending = false; backSeq++; hungBack = false; pageBackFrom = null; root.removeCallbacks(backTimeout); root.removeCallbacks(backCheck);   // 「回上一页」的 2.5 秒看门狗也要撤: 否则回前台后它发现地址没变就把 App 退了
        super.onStop();
    }
    @Override
    protected void onDestroy() {
        if (settingsDlg != null) { try { settingsDlg.dismiss(); } catch (Exception ignored) {} settingsDlg = null; }
        dbgAct = null; dbgIme = null;   // 调试包用的静态引用别攥着旧 Activity
        try { root.removeCallbacks(backTimeout); root.removeCallbacks(backCheck); root.removeCallbacks(loadTimeout); root.removeCallbacks(keepOff); } catch (Exception ignored) {}
        errView = null; errText = null; errBtnOk = errBtnSet = null;
        if (ms != null) { try { ms.setActive(false); ms.release(); } catch (Throwable ignored) {} ms = null; }   // 会话跟着 Activity 走, 不留成"最近管过媒体键的"
        if (web != null) { hideCustom(); web.stopLoading(); web.removeJavascriptInterface("HGAndroid"); web.setWebChromeClient(null); web.setWebViewClient(new WebViewClient()); root.removeView(web); web.destroy(); web = null; }
        super.onDestroy();
    }

    // 问页面: 这台电视的 <video> 能不能解 H.264 / HEVC(和真正播放用的是同一套判断, 不靠机型猜)
    private static final String TV_CODEC_JS = "(function(){ try{ var v = document.createElement('video'); function t(m){ var r = v.canPlayType(m); return (r === 'probably' || r === 'maybe') ? '能解' : '不能'; } return 'H.264 ' + t('video/mp4; codecs=\"avc1.42E01E\"') + ' · HEVC ' + t('video/mp4; codecs=\"hvc1.1.6.L93.B0\"') + ' · AAC ' + t('audio/mp4; codecs=\"mp4a.40.2\"'); }catch(e){ return ''; } })()";
    private static int chromeMajor(String ua) {
        try { java.util.regex.Matcher m = java.util.regex.Pattern.compile("Chrome/(\\d+)").matcher(String.valueOf(ua)); return m.find() ? Integer.parseInt(m.group(1)) : 0; } catch (Throwable e) { return 0; }
    }
    // 「这台电视」信息行: 机型 · 系统版本 · 内核(WebView)版本。电视的系统版本新不代表内核新(上游用户实测: Android 11 的电视内核只有 83)
    private String tvInfoText() {
        String ua = "";
        try { ua = WebSettings.getDefaultUserAgent(this); } catch (Throwable ignored) {}
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("Chrome/(\\d+(?:\\.\\d+)*)").matcher(ua);
        String chrome = m.find() ? m.group(1) : "?";
        String core = "";
        if (Build.VERSION.SDK_INT >= 26) {
            try { android.content.pm.PackageInfo p = WebView.getCurrentWebViewPackage(); if (p != null && p.versionName != null && !p.versionName.equals(chrome)) core = " (" + p.versionName + ")"; } catch (Throwable ignored) {}   // 和 UA 里的一样就不重复写
        }
        String model = Build.MODEL == null ? "?" : Build.MODEL.trim();
        String t = "这台电视: " + model + " · Android " + Build.VERSION.RELEASE + " · 内核 Chromium " + chrome + core;
        if (chromeMajor(ua) > 0 && chromeMajor(ua) < 80) t += "\n(内核太旧: 页面要求 Chromium 80 以上, 可能显示空白; 请在电视的应用商店更新「Android System WebView」)";
        return t;
    }
    // ---- 服务器设置(地址/账号/密码): 首次启动、菜单键、或服务器要登录时弹 ----
    private void showSettings(String msg, HttpAuthHandler handler) {
        if (handler != null) { try { handler.cancel(); } catch (Exception ignored) {} }   // 调用方一律先 cancel: 保存后 load() 会整页重发
        if (isFinishing() || isDestroyed()) return;
        try { root.removeCallbacks(loadTimeout); } catch (Exception ignored) {}   // 弹设置框(多半是 401): 15 秒的加载超时别再在设置框后面叠一个说明页
        if (settingsDlg != null && settingsDlg.isShowing()) return;   // 已经开着: 不叠第二个
        if (!hasWindowFocus()) { pendingSettingsMsg = msg == null ? "" : msg; return; }   // 窗口还没拿到焦点(冷启动时 401 来得比首帧还快; 或正按着 HOME 在桌面): 现在弹的话遥控器按键会打到后面的网页上 → 等拿到焦点再弹(onWindowFocusChanged)
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        box.setPadding(pad, pad / 2, pad, 0);
        if (msg != null && !msg.isEmpty()) { TextView t = new TextView(this); t.setText(msg); t.setPadding(0, 0, 0, pad); box.addView(t); }
        final NavEditText eUrl = new NavEditText(this); eUrl.setHint("服务器地址"); eUrl.setSingleLine(true); eUrl.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); eUrl.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_FULLSCREEN); eUrl.setText(initUrl()); box.addView(eUrl);   // setSingleLine 必须在 setInputType 前面: 它会把输入类型设的转换(如密码掩码)换掉
        // 用户名框关掉联想(NO_SUGGESTIONS): 联想弹窗会抢走窗口焦点, 遥控器方向键就卡死在输入框里(模拟器实测)
        final NavEditText eUser = new NavEditText(this); eUser.setHint("用户名"); eUser.setSingleLine(true); eUser.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS); eUser.setImeOptions(EditorInfo.IME_ACTION_NEXT | EditorInfo.IME_FLAG_NO_FULLSCREEN); eUser.setText(sp.getString("user", "")); box.addView(eUser);
        // 三个输入框都带 IME_FLAG_NO_FULLSCREEN: 别让输入法开成全屏编辑页把设置框整个盖掉(手机横屏上的 Gboard 默认就这么干), 键盘只做浮层
        final NavEditText ePass = new NavEditText(this); ePass.setHint("密码"); ePass.setSingleLine(true); ePass.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD); ePass.setTransformationMethod(android.text.method.PasswordTransformationMethod.getInstance()); ePass.setImeOptions(EditorInfo.IME_ACTION_DONE | EditorInfo.IME_FLAG_NO_FULLSCREEN); ePass.setText(sp.getString("pass", "")); box.addView(ePass);   // 以前 setSingleLine 在后把掩码冲掉了: 密码在电视上明文显示
        // 调试包才有的诊断行: 真电视上排查"键盘开着却判断不出来"(正式包 FLAG_DEBUGGABLE 不置位, 这行不存在)。
        // 除了按键时刷新, 还跟着布局刷新(键盘弹出/收起会改布局); setText 会再触发布局, 所以内容没变就不重设, 免得自己转圈
        // 「这台电视」信息行(正式包也显示): 真电视上接不了 adb, 排查"页面空白 / 放不了 / 卡"全靠它 —— 机型、系统、内核版本、H.264/HEVC 能不能解
        final TextView devInfo = new TextView(this); devInfo.setTextSize(12); devInfo.setTextColor(0xff999999); devInfo.setPadding(0, pad / 3, 0, 0); box.addView(devInfo);
        devInfo.setText(tvInfoText());
        if (web != null) {
            try { web.evaluateJavascript(TV_CODEC_JS, new android.webkit.ValueCallback<String>() { @Override public void onReceiveValue(String r) {
                if (r == null || r.length() < 5) return;
                try { String more = new org.json.JSONTokener(r).nextValue().toString(); if (more.length() > 0) devInfo.setText(tvInfoText() + "\n" + more); } catch (Exception ignored) {}
            } }); } catch (Exception ignored) {}
        }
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
                @Override public void onClick(DialogInterface d, int w) { cancelSettings(); }
            })
            // 能用返回键关掉(= 取消)。以前 setCancelable(false): 遥控器返回键在设置框里完全没反应, 只能选保存或取消
            .setCancelable(true)
            .setOnCancelListener(new DialogInterface.OnCancelListener() { @Override public void onCancel(DialogInterface d) { cancelSettings(); } })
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
                firstRun = false;   // 保存过一次以后就是「配置过的电视」(以前没改: 这次会话里再开设置框点取消会直接退出 App)
                sp.edit().putString("url", url).putString("user", u).putString("pass", p).putString("cred_origin", u.isEmpty() ? "" : co).apply();
                if (web != null) web.clearCache(true);
                dlg.dismiss();
                load();
            }
        });
        // 地址改成别的服务器(origin 变了) → 清空预填的账号密码, 免得旧密码被存给新主机。
        // last 必须初始化成"打开对话框时的 origin": 监听器是在 setText 之后才挂的, 初始为 null 会把用户的第一次编辑/整段替换跳过去。
        // 用户名/密码**各自**记"是不是这次对话框里亲手输的": 只改过用户名、密码还是原服务器预填的, 换服务器时密码照样不能带走。
        eUrl.addTextChangedListener(new android.text.TextWatcher() {
            String last = originOf(initUrl());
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
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { int r = navAdvance(id, e, v); if (r == 0) return false; if (r == 1) eUser.requestFocus(); return true; }
        });
        eUser.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { int r = navAdvance(id, e, v); if (r == 0) return false; if (r == 1) ePass.requestFocus(); return true; }
        });
        ePass.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override public boolean onEditorAction(TextView v, int id, KeyEvent e) { int r = navAdvance(id, e, v); if (r == 0) return false; if (r == 1) dlg.getButton(AlertDialog.BUTTON_POSITIVE).performClick(); return true; }
        });
        // 首次使用: 焦点落到用户名(软键盘随之弹出); 以后(菜单键)改设置: 焦点到"保存", 不乱弹键盘。
        // 必须排在窗口第一次布局之后: 紧跟 show() 调用时偶尔被对话框的默认焦点(第一个输入框)盖掉(模拟器复现过两种落点)
        // 以前是"用户名为空就聚焦用户名并弹键盘": 不要账号的服务器上每次打开设置都会弹键盘挡住半个框。
        // 现在只有「还没填过账号」且(首次使用 或 服务器要求登录)才聚焦用户名; 内置账号的首次使用账号已填好 → 焦点在「保存」, 不弹键盘(否则按返回要先收键盘, 首启按返回退出这一步要多按一下)
        final boolean firstUse = sp.getString("user", "").isEmpty() && (firstRun || (msg != null && msg.contains("登录")));
        // 焦点在「保存」时键盘不该开着。有的电视(索尼 KD-55X9500G 实测)的输入法在对话框刚弹出、第一个输入框短暂拿到焦点时就自己弹出来,
        // 之后焦点挪到「保存」它也不收 → 键盘吃掉 OK,「按 OK 保存即进入」按了没反应。开框 350 毫秒后把它收掉(焦点在用户名框的首次使用/要求登录除外: 那时键盘就该开)
        if (!firstUse) dlg.getWindow().getDecorView().postDelayed(new Runnable() { @Override public void run() {
            if (!dlg.isShowing()) return;
            try { android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE); if (imm != null) imm.hideSoftInputFromWindow(dlg.getWindow().getDecorView().getWindowToken(), 0); } catch (Throwable ignored) {}
        } }, 350);
        dlg.getWindow().getDecorView().post(new Runnable() { @Override public void run() { try { if (firstUse) eUser.requestFocus(); else dlg.getButton(AlertDialog.BUTTON_POSITIVE).requestFocus(); } catch (Exception ignored) {} } });
        // 方向键: 地址 → 用户名 → 密码 → 保存(回到上一个用 ↑), 由 NavEditText 自己的按键监听处理(排在输入法后面: 键盘开着时键盘先挑)
        final View saveBtn = dlg.getButton(AlertDialog.BUTTON_POSITIVE);
        eUrl.navDown = eUser; eUser.navUp = eUrl; eUser.navDown = ePass; ePass.navUp = eUser; ePass.navDown = saveBtn;
        // 保存/取消 两个按钮: ↑ 回密码框, ←/→ 互切(系统自带的焦点搜索在这两个按钮之间不可靠: 模拟器实测按 ← 还停在"保存"上, 遥控器就按不到"取消")
        final View cancelBtn = dlg.getButton(AlertDialog.BUTTON_NEGATIVE);
        saveBtn.setOnKeyListener(new View.OnKeyListener() {
            final ConfirmUp cu = new ConfirmUp();
            @Override public boolean onKey(View v, int code, KeyEvent e) {
                if (isConfirmKey(code)) return cu.key(v, code, e);   // isConfirmKey 是隐藏 API, 自己比   // OK/回车只点自己(系统会把"取消"上的回车转去点"保存")
                if (e.getAction() != KeyEvent.ACTION_DOWN) return false;
                if (code == KeyEvent.KEYCODE_DPAD_UP) return ePass.requestFocus();
                if (code == KeyEvent.KEYCODE_DPAD_LEFT || code == KeyEvent.KEYCODE_DPAD_RIGHT) return cancelBtn != null && cancelBtn.requestFocus();
                return false;
            }
        });
        if (cancelBtn != null) cancelBtn.setOnKeyListener(new View.OnKeyListener() {
            final ConfirmUp cu = new ConfirmUp();
            @Override public boolean onKey(View v, int code, KeyEvent e) {
                if (isConfirmKey(code)) return cu.key(v, code, e);   // isConfirmKey 是隐藏 API, 自己比   // OK/回车只点自己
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
    // 「下一项/完成」的来源有两种, 输入法报上来时都是 e==null: ① 屏幕键盘上的下一项/完成键; ② 硬件回车 —— 只要输入框有输入连接,
    // 硬件回车(ENTER)会先被输入法接走再转成「完成」(TextView.dispatchKeyEventFromIme), 输入框自己的按键监听根本收不到(tv31 实测加日志确认)。
    // 所以有的电视遥控器/手柄的 OK 发的是 ENTER 时, 以前在密码框上按 OK = 直接保存, 永远打不开键盘。
    // 区分办法: 键盘没开着时屏幕键盘的键按不到 → 这时的「完成」只能是硬件回车(遥控器 OK) → 当成 OK 处理(打开键盘), 不换栏/不保存。
    // (不按"是不是真键盘"区分: adb 注入的事件和蓝牙遥控器在 InputDevice 里都可能报成全键盘, 分不出来; 真键盘换栏用 ↑/↓)
    // 返回: 0 = 不认(交给系统) / 1 = 换栏(或提交保存) / 2 = 认下了但只是打开键盘, 不换栏
    static int navAdvance(int id, KeyEvent e, TextView v) {
        dlog("onEditorAction id=" + id + " e=" + (e == null ? "null" : (e.getKeyCode() + "/" + e.getAction())) + " imeOpen=" + imeOpen(v));
        if (e != null) return 2;   // 系统抬起时来问: 动作在按下时已经做过, 认下但不再做
        if (id != EditorInfo.IME_ACTION_NEXT && id != EditorInfo.IME_ACTION_DONE) return 0;
        if (!imeOpen(v)) { showSoftKeyboard(v); return 2; }
        return 1;
    }
    static void showSoftKeyboard(View v) {
        android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) v.getContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE);
        if (imm != null) { v.requestFocus(); imm.showSoftInput(v, 0); }
    }
    static void dlog(String m) { if (dbgAct != null) Log.i("hongguo-tv-key", m); }   // 只有调试包有 dbgAct → 正式包不打日志
    static String dev(KeyEvent e) { try { android.view.InputDevice d = e.getDevice(); return d == null ? "null" : (d.getName() + "/kb=" + d.getKeyboardType() + "/virtual=" + d.isVirtual()); } catch (Throwable x) { return "err"; } }
    static boolean imeOpen(View v) {
        try {
            android.view.WindowInsets wi = Build.VERSION.SDK_INT >= 23 ? v.getRootWindowInsets() : null;   // API 23 才有(以前没判版本: Android 5 上抛 NoSuchMethodError 被下面吃掉, 永远返回 false)
            if (Build.VERSION.SDK_INT >= 30 && wi != null) return wi.isVisible(android.view.WindowInsets.Type.ime());
            if (Build.VERSION.SDK_INT >= 23 && wi != null && wi.getSystemWindowInsetBottom() - wi.getStableInsetBottom() > Math.max(150, (int) (100 * v.getResources().getDisplayMetrics().density))) return true;   // 阈值按密度算(4K 电视上 150 像素不到 50dp)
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
            if (isConfirmKey(code)) dlog("onKey " + code + " " + (down ? "DOWN" : "UP") + " dev=" + dev(e));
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
            if (isConfirmKey(code)) {
                if (!down) return true;                               // 抬起事件不交给系统: 系统会在抬起时把回车转给下一个控件
                if (imeOpen(this)) return true;                       // 键盘开着: 输入法没要的确认键就地吃掉(换栏/保存用屏幕键盘上的「下一项/完成」)
                if (e.getRepeatCount() == 0) showSoftKeyboard(v);     // 键盘收着: OK(DPAD_CENTER/ENTER/手柄 A 键, 以及真键盘回车) = 打开键盘, 不跳栏、不保存
                return true;
            }
            return false;
        }
        @Override public boolean dispatchKeyEventPreIme(KeyEvent e) { if (dbgIme != null) dbgIme.setText(dbgText(this)); return super.dispatchKeyEventPreIme(e); }
        static String dbgText(View v) {
            try {
                android.view.WindowInsets wi = Build.VERSION.SDK_INT >= 23 ? v.getRootWindowInsets() : null;   // API 23 才有: 调试包跑在 Android 5 上也不能抛 NoSuchMethodError
                android.graphics.Rect r = new android.graphics.Rect(); v.getWindowVisibleDisplayFrame(r);
                String a = "";
                if (dbgAct != null && Build.VERSION.SDK_INT >= 23 && dbgAct.getRootWindowInsets() != null) {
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
        public void fs(final boolean on) { runOnUiThread(new Runnable() { @Override public void run() { inFs = on; applyImmersive(); } }); }
        @JavascriptInterface
        public void mediaState(final boolean playing) { runOnUiThread(new Runnable() { @Override public void run() { setMediaPlaying(playing); } }); }   // 页面里的视频 起播/暂停/播完 → 系统按这个决定媒体键发给我们还是别的 App
        @JavascriptInterface
        public void keepScreenOn(final boolean on) { runOnUiThread(new Runnable() { @Override public void run() { setKeepScreen(on); } }); }
        @JavascriptInterface
        public void openSettings() { runOnUiThread(new Runnable() { @Override public void run() { showSettings(null, null); } }); }   // 页面里的「电视设置」按钮(遥控器没有菜单键的电视靠它)
        // 网页里的输入框打字: 页面判断"键盘没开着时在输入框上按了 OK" → 让壳弹键盘(WebView 的键盘归壳管, 页面自己弹不出来)
        @JavascriptInterface
        public void showIme() { runOnUiThread(new Runnable() { @Override public void run() {
            if (web == null || settingsDlg != null || isFinishing() || isDestroyed()) return;
            if (customView != null || (errView != null && errView.getVisibility() == View.VISIBLE)) return;   // 说明页/全屏自定义视图盖着网页: 别在后面弹键盘
            try {
                android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (imm == null) return;
                // 不要调 web.requestFocus(): 网页里明明已经聚焦着输入框, 再让 WebView "请求焦点" 会让内核把焦点重置到页面第一个可聚焦元素上(模拟器实测: 焦点从搜索框跳到「搜索」标签)
                imm.restartInput(web); imm.showSoftInput(web, 0);
            } catch (Throwable ignored) {}
        } }); }
        // 调试包专用: 一步一步试"弹键盘"的三个动作, 看是哪一步把网页里的焦点带跑了(正式包 dbgAct 为空, 调了没反应)
        @JavascriptInterface
        public void dbgImeStep(final int n) { if (dbgAct == null) return; runOnUiThread(new Runnable() { @Override public void run() {
            if (web == null) return;
            try {
                android.view.inputmethod.InputMethodManager imm = (android.view.inputmethod.InputMethodManager) getSystemService(INPUT_METHOD_SERVICE);
                if (n == 1) { boolean r = web.requestFocus(); dlog("dbgImeStep1 requestFocus=" + r); }
                else if (n == 2) { imm.restartInput(web); dlog("dbgImeStep2 restartInput done active=" + imm.isActive(web)); }
                else if (n == 3) { boolean r = imm.showSoftInput(web, 0); dlog("dbgImeStep3 showSoftInput=" + r); }
                else if (n == 4) { web.goBack(); dlog("dbgStep4 web.goBack() 调完"); }
                else if (n == 5) { web.evaluateJavascript("history.back(); 'x'", null); dlog("dbgStep5 history.back() 调完"); }
                else if (n == 6) { web.loadUrl(web.getUrl()); dlog("dbgStep6 loadUrl(当前) 调完"); }
                else if (n == 7) { root.clearFocus(); dlog("dbgStep7 root.clearFocus() 调完 webFocus=" + web.hasFocus()); }
                else if (n == 8) { root.setFocusableInTouchMode(true); root.requestFocus(); dlog("dbgStep8 让外层容器抢走焦点 webFocus=" + web.hasFocus()); }
                else if (n == 9) { root.setFocusable(false); root.setFocusableInTouchMode(false); dlog("dbgStep9 容器恢复不可聚焦"); }
            } catch (Throwable t) { dlog("dbgImeStep " + n + " ex " + t); }
        } }); }
        // 调试包专用: 看视图焦点归谁(正式包返回空)
        @JavascriptInterface
        public String dbgFocus() { if (dbgAct == null) return ""; final String[] out = {""}; runOnUiThread(new Runnable() { @Override public void run() {
            try { View f = root == null ? null : root.findFocus();
                out[0] = "web.hasFocus=" + (web != null && web.hasFocus()) + " web.winFocus=" + (web != null && web.hasWindowFocus()) + " root.hasFocus=" + (root != null && root.hasFocus()) + " act.winFocus=" + hasWindowFocus() + " findFocus=" + (f == null ? "null" : f.getClass().getSimpleName()) + " custom=" + (customView != null) + " errVis=" + (errView != null && errView.getVisibility() == View.VISIBLE) + " dlg=" + (settingsDlg != null && settingsDlg.isShowing());
            } catch (Throwable t) { out[0] = "ex " + t; }
        } }); try { Thread.sleep(300); } catch (Exception ignored) {} return out[0]; }
        // 调试包专用: 看内核的前进后退列表(正式包返回空)
        @JavascriptInterface
        public String dbgNav() { if (dbgAct == null) return ""; final String[] out = {""}; runOnUiThread(new Runnable() { @Override public void run() {
            if (web == null) { out[0] = "no-web"; return; }
            try { android.webkit.WebBackForwardList h = web.copyBackForwardList(); StringBuilder b = new StringBuilder("canGoBack=" + web.canGoBack() + " idx=" + h.getCurrentIndex() + " n=" + h.getSize() + " url=" + web.getUrl());
                for (int i = 0; i < h.getSize(); i++) b.append(" [" + i + "] " + h.getItemAtIndex(i).getUrl());
                out[0] = b.toString(); } catch (Throwable t) { out[0] = "ex " + t; }
        } }); try { Thread.sleep(400); } catch (Exception ignored) {} return out[0]; }
        // 键盘现在开没开: 页面靠它决定输入框上的回车是"换栏/搜索"还是"打开键盘"。在输入法线程上被调, 要回到界面线程读
        @JavascriptInterface
        public boolean isImeOpen() {
            final WebView w = web; if (w == null || settingsDlg != null) return false;   // 设置框开着: 网页里的输入框不该再弹键盘
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) return imeOpen(w);   // 本来就在界面线程
            final boolean[] r = new boolean[1];
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(new Runnable() { @Override public void run() { try { if (w == web && !isFinishing() && !isDestroyed()) r[0] = imeOpen(w); } finally { done.countDown(); } } });   // 期间内核崩溃重建过/已经退出: 这个 WebView 已经不在界面上了, 当作没开
            try { done.await(2, java.util.concurrent.TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }   // 界面线程卡住: 最多等 2 秒, 当作没开
            return r[0];
        }
    }

    // ---- 页面里万一走了元素全屏(浏览器路径): 用原生全屏容器显示 ----
    private void hideCustom() {
        if (customView == null) return;
        root.removeView(customView); customView = null;
        if (customCb != null) { customCb.onCustomViewHidden(); customCb = null; }
        if (web != null) web.setVisibility(View.VISIBLE);
    }

    private final class Chrome extends WebChromeClient {
        // 有的电视自带 WebView(极米 H3S / Android 9 实测, 上游 hongguo-tv #8)在这一步不判空: 页面建第一个 <video> 时来要"默认海报", 回 null 它当场闪退。
        // 给一张透明的 1x1 位图: 看不见, 也不让它崩
        @Override
        public android.graphics.Bitmap getDefaultVideoPoster() {
            dlog("内核来要默认视频海报");
            if (posterBmp == null) { posterBmp = android.graphics.Bitmap.createBitmap(1, 1, android.graphics.Bitmap.Config.ARGB_8888); posterBmp.eraseColor(Color.TRANSPARENT); }
            return posterBmp;
        }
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
        public void onPageStarted(WebView v, String url, android.graphics.Bitmap favicon) {
            authTries = 0; loadErr = false; setKeepScreen(false); setMediaPlaying(false);   // 整页重载: 之前的视频没了
            v.evaluateJavascript(SHIM, null);
        }
        @Override
        public void onPageFinished(WebView v, String url) {
            root.removeCallbacks(loadTimeout);
            if (pageBackFrom != null && url != null && !url.equals(pageBackFrom)) { root.removeCallbacks(backCheck); backCheck.run(); }   // 「回上一页」已经到了: 马上收尾, 不用干等 2.5 秒(这期间返回键被吞)。地址没变(同一页加载完)不算
            if (!loadErr) hideError();   // 页面真加载出来了(含「超时说明页已经弹出、之后又加载完」的情况); 出过错的保留说明页
            v.evaluateJavascript(SHIM, null);
        }
        // 页面内核进程崩了/被系统杀了(API 26+): 默认做法(返回 false)是整个 App 跟着被杀退回桌面
        @Override
        public boolean onRenderProcessGone(WebView v, android.webkit.RenderProcessGoneDetail detail) {
            boolean crash = true;
            try { crash = detail.didCrash(); } catch (Exception ignored) {}
            return recreateWeb(v, crash ? "页面内核崩溃, 正在重新加载…" : "页面被系统回收, 正在重新加载…");
        }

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
        public void onReceivedSslError(WebView v, final android.webkit.SslErrorHandler handler, android.net.http.SslError err) {
            // https 地址证书不对(自签名/过期/被中间人): 默认实现是悄悄取消 → 电视上一个提示都没有, 就是黑屏。这里取消 + 中文说明页(不提供「继续访问」: 电视上没法判断证书该不该信)
            try { handler.cancel(); } catch (Exception ignored) {}
            if (err != null && err.getUrl() != null && isSameOrigin(err.getUrl())) { loadErr = true; showError("服务器证书不对(https): 地址没填错的话, 请确认连的是自己的服务器\n" + sp.getString("url", DEFAULT_URL), 0); }
        }
        @Override
        public void onReceivedHttpAuthRequest(WebView v, HttpAuthHandler handler, String host, String realm) {
            // 只对自家服务器主机给凭据: 页面里第三方图片/CDN 若回 401 也来问, 把 Basic Auth 账号密码送出去就是凭据泄露
            String sh = serverHost();
            if (sh == null || !sh.equalsIgnoreCase(host)) { handler.cancel(); return; }
            if (!originOf(sp.getString("url", DEFAULT_URL)).equals(sp.getString("cred_origin", ""))) { authRejected = true; showSettings("服务器(" + host + ")要求登录, 请输入账号密码", handler); return; }   // 换了服务器还没重输账号(showSettings 里会 cancel)
            String u = sp.getString("user", ""), p = sp.getString("pass", "");
            long now = android.os.SystemClock.elapsedRealtime();
            if (now - lastAuthMs > 10000) { authBurst = 0; lastAuthMs = now; }   // 按"10 秒窗口内的爆发"计数(固定窗口: 以前每次挑战都续时间, 窗口永远关不上)
            if (!u.isEmpty() && handler.useHttpAuthUsernamePassword() && authBurst < 120) { authBurst++; handler.proceed(u, p); }   // true = 这次请求还没试过凭据(并行的每个子资源各算一次)
            else if (!u.isEmpty() && !handler.useHttpAuthUsernamePassword() && authTries < 3) { authTries++; handler.proceed(u, p); }   // 被拒过: 最多再兜底 3 次(不是 1 次: 改完密码保存后, 一批并行的请求里第二个会在系统记住新凭据之前就到, 只兜 1 次会把它误判成「账号或密码不对」而弹设置框; 主框架 401 时上面已经置 99)
            else { authRejected = true; showSettings((u.isEmpty() ? "服务器(" + host + ")要求登录" : handler.useHttpAuthUsernamePassword() ? "登录验证次数异常(" + host + "), 请重新输入" : "账号或密码不对(" + host + "), 请重新输入"), handler); }
        }
        // 主框架 401 = 头里带的凭据不对(子资源不算): 直接弹设置
        @Override
        public void onReceivedHttpError(WebView v, WebResourceRequest req, android.webkit.WebResourceResponse resp) {
            if (!req.isForMainFrame() || resp == null || !isSameOrigin(req.getUrl().toString())) return;
            int st = resp.getStatusCode();
            if (st == 401) { authTries = 99; authRejected = true; loadErr = true; showSettings(sp.getString("user", "").isEmpty() ? "服务器要求登录, 请输入账号密码" : "账号或密码不对, 请重新输入", null); return; }
            if (st >= 400) {   // 路径不对(404)/服务器自己出错: 以前把服务器的原始报错页直接晾在电视上
                loadErr = true;
                showError("服务器返回错误 HTTP " + st + (st == 404 ? "(地址的路径不对, 应该以 /ui 结尾)" : st == 403 ? "(服务器拒绝访问)" : st == 502 || st == 503 ? "(服务器暂时不可用, 稍后重试)" : "") + "\n" + sp.getString("url", DEFAULT_URL) + "\n按 OK 重试, 或进「服务器设置」检查地址", 0);
            }
        }

        @Override
        public void onReceivedError(WebView v, WebResourceRequest req, android.webkit.WebResourceError err) {
            // 连不上(地址错/服务器没开/不在同一个网络): 给中文说明页(以前只有一条 3 秒提示 + 系统的英文白页)
            if (req.isForMainFrame()) { loadErr = true; showError("连不上服务器: " + err.getDescription() + "\n" + sp.getString("url", DEFAULT_URL) + "\n确认电视和服务器在同一个网络、服务器已经开机;\n地址变了就进「服务器设置」改", 0); }
        }
        @Override
        public void onReceivedError(WebView v, int code, String desc, String failingUrl) {   // API 21-22 的老签名
            // 老签名分不清主框架/子资源: 只提示"自家服务器上的页面地址"失败(路径不像图片/脚本的), 也不用 v.getUrl()(新地址加载失败时它还指着旧页)
            // 只认「页面地址」失败: 配置的地址, 或 WebView 当前显示着的地址。以前按「没有文件扩展名」猜: /stream、/play 这类接口没有扩展名, 一出错就被当成整页失败
            String cfg = sp.getString("url", DEFAULT_URL), cur = v == null ? null : v.getUrl();
            if (failingUrl != null && isSameOrigin(failingUrl) && (noFrag(failingUrl).equals(noFrag(cfg)) || (cur != null && noFrag(failingUrl).equals(noFrag(cur))))) { loadErr = true; showError("连不上服务器: " + desc + "\n" + cfg + "\n确认电视和服务器在同一个网络、服务器已经开机", 0); }
        }
    }
}
