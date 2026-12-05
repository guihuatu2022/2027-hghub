package com.hghub.huangguo;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * HGhub 复刻版 Android 壳：全屏竖屏 WebView。
 * 1.2.0.2：前端页面打进 APK 的 assets 里（assets/hghub/index.html +
 * hls.min.js），打开先加载本地页面（秒开、弱网也能看到界面），
 * 列表/播放再联网拉；相对路径以当前线路为 base，API 仍走服务器。
 * 播放走直连 CDN（默认）或服务端代理（备用）。
 * 1.2.0.8 优选 IP：首屏先拉 cf.090227.xyz 的优选 IP（有缓存直接用缓存秒开、
 * 后台刷新，没缓存最多等约 3 秒），再加载本地页面，这样首屏 /api/* 就能
 * 走优选 IP；拦截时用优选 IP 连 443、SNI 写该域名（Cloudflare 证书校验
 * 正常），并转发 Cookie、禁 gzip（Accept-Encoding: identity），失败回退
 * 默认节点。
 * 1.2.0.9 三条线路：构建时注入 LINE1/LINE2/LINE3（按优先级排序），冷启动
 * 永远从第一条线开始；当前线路主框架加载失败、或对它的请求返回 5xx 时，
 * 自动切下一条线重新加载，不把切换结果存进本地（无粘性回退）；三条线都
 * 失败才转到手动输入地址界面兜底。优选域名就是三条线路的 host，换服务器
 * 只需构建时换环境变量。
 */
public class MainActivity extends Activity {

    private static final String PREFS = "hghub";
    // 1.2.0.9：手动地址改存 app_url_v2。老版本的 app_url 里存的可能是主地址、
    // 也可能是回退后写死的直连 IP，会盖住新版三条线路，首次运行就删掉（见
    // migrateLegacyPrefs）。优选 IP 缓存 pref_ip / pref_isp 不受影响。
    private static final String KEY_URL = "app_url_v2";
    private static final String LEGACY_KEY_URL = "app_url";
    private static final String KEY_PREF_IP_ENABLED = "pref_ip_enabled";
    private static final String PREF_IP_BASE_UA =
            "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120 Mobile Safari/537.36";

    private static String appendAppSecret(String ua) {
        String base = ua != null ? ua : "";
        if (BuildConfig.APP_SECRET != null && !BuildConfig.APP_SECRET.isEmpty()) {
            return base.isEmpty()
                    ? ("HGClient/" + BuildConfig.APP_SECRET)
                    : (base + " HGClient/" + BuildConfig.APP_SECRET);
        }
        return base;
    }

    private WebView webView;
    // 1.2.0.5 优选 IP：cf.090227.xyz 上别人测好的 CF 优选 IP。
    // 默认关闭（直连）；仅当用户在设置里显式开启并写入 SharedPreferences 时启用。
    private volatile String prefIp = null;
    private volatile boolean prefIpEnabled = false;
    private volatile String baseUrl = null;
    // 1.2.0.9 线路状态（只在内存里，冷启动从第一条线重新开始）：
    private volatile int lineIndex = 0;              // 当前用第几条线路（0 起）
    private volatile boolean customUrl = false;      // 手动输入的地址不参与线路轮换
    private volatile boolean linesExhausted = false; // 三条线都失败、已转手动界面

    /** 从 URL 取 host，解析失败返回 null。 */
    private static String hostOf(String url) {
        if (url == null || url.isEmpty()) return null;
        try { return new URL(url).getHost(); } catch (Exception e) { return null; }
    }

    /** 构建时注入的三条线路（按优先级排序），过滤掉空值。 */
    private static String[] lineUrls() {
        String[] raw = { BuildConfig.LINE1_URL, BuildConfig.LINE2_URL, BuildConfig.LINE3_URL };
        List<String> out = new ArrayList<>();
        for (String u : raw) {
            if (u != null && !u.isEmpty()) out.add(u);
        }
        return out.toArray(new String[0]);
    }

    /** 是否为优选域名：三条线路中任意一条的 host。 */
    private static boolean isPrefHost(String host) {
        if (host == null || host.isEmpty()) return false;
        for (String u : lineUrls()) {
            if (host.equals(hostOf(u))) return true;
        }
        return false;
    }
    private FrameLayout fullscreenContainer;
    private TextView fullscreenToast;
    private View customView;
    private WebChromeClient webChromeClient;
    private WebChromeClient.CustomViewCallback customViewCallback;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Runnable hideFullscreenToastTask = new Runnable() {
        @Override public void run() {
            if (fullscreenToast != null) fullscreenToast.setVisibility(View.GONE);
        }
    };

    /** 全屏容器：在 dispatchTouchEvent 层捕获滑动，避免 customView 禁止拦截导致手势失效。 */
    private final class FullscreenFrameLayout extends FrameLayout {
        private final float edgeIgnorePx;
        private final float bottomIgnorePx;
        private final float swipeThresholdPx;
        private float downX;
        private float downY;
        private boolean tracking;
        private boolean swiping;

        FullscreenFrameLayout(Context context) {
            super(context);
            float density = context.getResources().getDisplayMetrics().density;
            this.edgeIgnorePx = 38f * density;      // 左右边缘避让 38dp（36-40dp 区间）
            this.bottomIgnorePx = 108f * density;   // 底部控制栏避让 108dp（96-120dp 区间）
            this.swipeThresholdPx = 52f * density;  // 滑动触发阈值 52dp（48-56dp 区间）
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            switch (ev.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    tracking = false;
                    swiping = false;
                    if (ev.getPointerCount() == 1) {
                        int w = getWidth();
                        int h = getHeight();
                        if (w > 0 && h > 0) {
                            float x = ev.getX();
                            float y = ev.getY();
                            if (x >= edgeIgnorePx && x <= w - edgeIgnorePx && y <= h - bottomIgnorePx) {
                                downX = x;
                                downY = y;
                                tracking = true;
                            }
                        }
                    }
                    boolean handled = super.dispatchTouchEvent(ev);
                    return handled || tracking;
                case MotionEvent.ACTION_POINTER_DOWN:
                    tracking = false;
                    if (swiping) return true;
                    return super.dispatchTouchEvent(ev);
                case MotionEvent.ACTION_MOVE:
                    if (swiping) return true;
                    if (tracking) {
                        if (ev.getPointerCount() > 1) {
                            tracking = false;
                        } else {
                            float dx = ev.getX() - downX;
                            float dy = ev.getY() - downY;
                            float adx = Math.abs(dx);
                            float ady = Math.abs(dy);
                            if ((ady > swipeThresholdPx && ady > adx * 1.5f)
                                    || (adx > swipeThresholdPx && adx > ady * 1.5f)) {
                                swiping = true;
                                MotionEvent cancel = MotionEvent.obtain(ev);
                                cancel.setAction(MotionEvent.ACTION_CANCEL);
                                super.dispatchTouchEvent(cancel);
                                cancel.recycle();
                                return true;
                            }
                            if (adx > swipeThresholdPx && ady > swipeThresholdPx) {
                                tracking = false;
                            }
                        }
                    }
                    return super.dispatchTouchEvent(ev) || tracking;
                case MotionEvent.ACTION_UP:
                    if (swiping) {
                        float dx = ev.getX() - downX;
                        float dy = ev.getY() - downY;
                        float adx = Math.abs(dx);
                        float ady = Math.abs(dy);
                        tracking = false;
                        swiping = false;
                        if (ady > swipeThresholdPx && ady > adx * 1.5f) {
                            dispatchFullscreenSwipe(dy < 0 ? "nextEp" : "prevEp");
                        } else if (adx > swipeThresholdPx && adx > ady * 1.5f) {
                            dispatchFullscreenSwipe(dx < 0 ? "nextDrama" : "prevDrama");
                        }
                        return true;
                    }
                    if (tracking) {
                        float dx = ev.getX() - downX;
                        float dy = ev.getY() - downY;
                        float adx = Math.abs(dx);
                        float ady = Math.abs(dy);
                        tracking = false;
                        if (ady > swipeThresholdPx && ady > adx * 1.5f) {
                            MotionEvent cancel = MotionEvent.obtain(ev);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            super.dispatchTouchEvent(cancel);
                            cancel.recycle();
                            dispatchFullscreenSwipe(dy < 0 ? "nextEp" : "prevEp");
                            return true;
                        }
                        if (adx > swipeThresholdPx && adx > ady * 1.5f) {
                            MotionEvent cancel = MotionEvent.obtain(ev);
                            cancel.setAction(MotionEvent.ACTION_CANCEL);
                            super.dispatchTouchEvent(cancel);
                            cancel.recycle();
                            dispatchFullscreenSwipe(dx < 0 ? "nextDrama" : "prevDrama");
                            return true;
                        }
                    }
                    return super.dispatchTouchEvent(ev);
                case MotionEvent.ACTION_CANCEL:
                    tracking = false;
                    swiping = false;
                    return super.dispatchTouchEvent(ev);
                default:
                    return super.dispatchTouchEvent(ev);
            }
        }
    }

    private final class HGNativeBridge {
        @JavascriptInterface
        public void showFullscreenToast(final String msg) {
            if (msg == null || msg.trim().isEmpty()) return;
            MainActivity.this.showFullscreenToast(msg.trim());
        }
    }

    private TextView createFullscreenToast() {
        float density = getResources().getDisplayMetrics().density;
        TextView tv = new TextView(this);
        tv.setTextColor(Color.WHITE);
        tv.setTextSize(14f);
        tv.setSingleLine(true);
        tv.setMaxWidth((int) (280 * density));
        int hPad = (int) (16 * density);
        int vPad = (int) (8 * density);
        tv.setPadding(hPad, vPad, hPad, vPad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xCC141419);
        bg.setCornerRadius(20f * density);
        bg.setStroke((int) Math.max(1f, density), 0x44FFFFFF);
        tv.setBackground(bg);
        tv.setElevation(8f * density);
        tv.setVisibility(View.GONE);
        return tv;
    }

    private void showFullscreenToast(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (fullscreenToast == null || customView == null) return;
                mainHandler.removeCallbacks(hideFullscreenToastTask);
                fullscreenToast.setText(msg);
                fullscreenToast.setVisibility(View.VISIBLE);
                fullscreenToast.bringToFront();
                mainHandler.postDelayed(hideFullscreenToastTask, 1800);
            }
        });
    }

    private void dispatchFullscreenSwipe(final String action) {
        String hint;
        if ("nextEp".equals(action)) hint = "切换下一集...";
        else if ("prevEp".equals(action)) hint = "切换上一集...";
        else if ("nextDrama".equals(action)) hint = "切换下一部...";
        else if ("prevDrama".equals(action)) hint = "切换上一部...";
        else hint = action;
        showFullscreenToast(hint);
        if (webView == null) return;
        mainHandler.post(new Runnable() {
            @Override public void run() {
                if (webView == null) return;
                webView.evaluateJavascript(
                        "window.__hgFullscreenSwipe && window.__hgFullscreenSwipe('" + action + "');",
                        null);
            }
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // 全屏沉浸
        getWindow().setFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN,
                WindowManager.LayoutParams.FLAG_FULLSCREEN);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        migrateLegacyPrefs();

        String url = savedUrl();
        if (url == null || url.isEmpty()) {
            showUrlSetup();
        } else {
            showWebView(url);
        }
    }

    /**
     * 老版本把地址存在 app_url 里（主地址，或回退后写死的直连 IP），
     * 它会盖住新版三条线路。首次运行新版时删掉这个老键；手动地址改用
     * app_url_v2，优选 IP 缓存 pref_ip / pref_isp 与网页端设置都不动。
     */
    private void migrateLegacyPrefs() {
        SharedPreferences p = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (p.contains(LEGACY_KEY_URL)) {
            p.edit().remove(LEGACY_KEY_URL).apply();
        }
    }

    private String savedUrl() {
        String fromPrefs = getSharedPreferences(PREFS, MODE_PRIVATE)
                .getString(KEY_URL, null);
        if (fromPrefs != null && !fromPrefs.isEmpty()) {
            return fromPrefs;
        }
        // 没存过手动地址：冷启动永远从第一条线路开始
        String[] lines = lineUrls();
        return lines.length > 0 ? lines[0] : null;
    }

    /** 首次打开：输入复刻版网页地址一次，保存在本地。 */
    private void showUrlSetup() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        root.setPadding(pad, pad * 3, pad, pad);

        TextView title = new TextView(this);
        title.setText("HGhub");
        title.setTextSize(28);
        root.addView(title);

        TextView hint = new TextView(this);
        hint.setText("输入复刻版网页地址（部署后的地址），只输一次，之后直接打开刷剧。");
        hint.setPadding(0, pad, 0, pad);
        root.addView(hint);

        EditText input = new EditText(this);
        input.setHint("https://…");
        String[] lines = lineUrls();
        if (lines.length > 0) {
            input.setText(lines[0]);
        }
        root.addView(input);

        Button open = new Button(this);
        open.setText("打开");
        open.setOnClickListener(v -> {
            String url = input.getText().toString().trim();
            if (!url.isEmpty()) {
                if (!url.startsWith("http://") && !url.startsWith("https://")) {
                    url = "https://" + url;
                }
                getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                        .putString(KEY_URL, url).apply();
                showWebView(url);
            }
        });
        root.addView(open);

        Button clear = new Button(this);
        clear.setText("清除已保存地址");
        clear.setOnClickListener(v -> {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .remove(KEY_URL).apply();
            input.setText("");
        });
        root.addView(clear);

        setContentView(root);
    }

    @SuppressLint("SetJavaScriptEnabled")
    private void showWebView(String url) {
        FrameLayout root = new FrameLayout(this);
        webView = new WebView(this);
        root.addView(webView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        fullscreenContainer = new FullscreenFrameLayout(this);
        fullscreenContainer.setBackgroundColor(Color.BLACK);
        fullscreenContainer.setClickable(true);
        fullscreenContainer.setFocusable(true);
        fullscreenContainer.setVisibility(View.GONE);
        fullscreenToast = createFullscreenToast();
        float density = getResources().getDisplayMetrics().density;
        FrameLayout.LayoutParams toastLp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        toastLp.topMargin = (int) (48 * density);
        fullscreenContainer.addView(fullscreenToast, toastLp);
        root.addView(fullscreenContainer, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT));
        setContentView(root);
        baseUrl = url;
        // 标记当前地址是第几条线路；不在三条线里就是手动地址，不参与轮换
        String[] lines = lineUrls();
        customUrl = true;
        lineIndex = 0;
        for (int i = 0; i < lines.length; i++) {
            if (lines[i].equals(url)) {
                lineIndex = i;
                customUrl = false;
                break;
            }
        }
        // 同步读取优选 IP 开关（默认 false 走直连），避免首屏请求早于 onPageFinished 被误拦截
        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        prefIpEnabled = prefs.getBoolean(KEY_PREF_IP_ENABLED, false);

        WebSettings s = webView.getSettings();
        s.setJavaScriptEnabled(true);                       // hls.js 需要
        s.setDomStorageEnabled(true);                       // 登录/历史/收藏
        s.setDatabaseEnabled(true);
        s.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        s.setMediaPlaybackRequiresUserGesture(false);       // 刷到即播
        s.setAllowFileAccess(true);                     // 读 assets 里的本地页面
        s.setAllowFileAccessFromFileURLs(true);
        s.setAllowUniversalAccessFromFileURLs(true);    // 本地页可请求服务器 API
        s.setAllowContentAccess(true);
        s.setLoadWithOverviewMode(true);
        s.setUseWideViewPort(true);
        s.setCacheMode(WebSettings.LOAD_DEFAULT);
        s.setTextZoom(100);
        if (BuildConfig.APP_SECRET != null && !BuildConfig.APP_SECRET.isEmpty()) {
            s.setUserAgentString(appendAppSecret(s.getUserAgentString()));
        }

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        cookies.setAcceptThirdPartyCookies(webView, true);
        webView.addJavascriptInterface(new HGNativeBridge(), "HGNative");

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                // 站内跳转留在 WebView 里
                view.loadUrl(url);
                return true;
            }

            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                WebResourceResponse local = interceptLocalAsset(request);
                if (local != null) return local;
                WebResourceResponse r = fetchViaPrefIp(request);
                return r != null ? r : super.shouldInterceptRequest(view, request);
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                super.onPageFinished(view, url);
                // 同步网页设置里的优选 IP 开关 + 运营商到 SharedPreferences，下次冷启动生效
                view.evaluateJavascript(
                        "(function(){try{return JSON.stringify({on:localStorage.getItem('hg_prefip'),isp:localStorage.getItem('hg_pref_isp')});}catch(e){return '{}';}})();",
                        new android.webkit.ValueCallback<String>() {
                            @Override
                            public void onReceiveValue(String v) {
                                try {
                                    SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
                                    if (v != null && v.contains("\"on\":\"false\"")) {
                                        prefIpEnabled = false;
                                        prefs.edit().putBoolean(KEY_PREF_IP_ENABLED, false).apply();
                                    } else if (v != null && v.contains("\"on\":\"true\"")) {
                                        prefIpEnabled = true;
                                        prefs.edit().putBoolean(KEY_PREF_IP_ENABLED, true).apply();
                                    }
                                    if (v != null) {
                                        Matcher im = Pattern.compile("\"isp\":\"(ct|cu|cmcc|auto)\"").matcher(v);
                                        if (im.find()) {
                                            String isp = im.group(1);
                                            if ("auto".equals(isp)) isp = "ct"; // 网页 auto 对应服务端 ct 列表
                                            String old = prefs.getString("pref_isp", "ct");
                                            if (!isp.equals(old)) {
                                                prefs.edit().putString("pref_isp", isp).apply();
                                                if (prefIpEnabled) fetchPrefIpOnly(); // 运营商换了，后台刷新优选 IP，下次加载生效
                                            }
                                        }
                                    }
                                } catch (Exception ignored) {}
                            }
                        });
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, android.webkit.WebResourceError error) {
                super.onReceivedError(view, request, error);
                // 只看主框架的加载失败，子资源失败不触发切线
                if (request != null && request.isForMainFrame()) {
                    advanceLine(view, request.getUrl() != null ? request.getUrl().toString() : "");
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request, WebResourceResponse errorResponse) {
                super.onReceivedHttpError(view, request, errorResponse);
                // 当前线路返回 5xx（如隧道未跑起来时的 530）就切下一条线
                if (errorResponse != null && errorResponse.getStatusCode() >= 500) {
                    advanceLine(view, request.getUrl() != null ? request.getUrl().toString() : "");
                }
            }
        });

        webChromeClient = new WebChromeClient() {
            @Override
            public void onShowCustomView(View view, CustomViewCallback callback) {
                if (customView != null) {
                    callback.onCustomViewHidden();
                    return;
                }
                customView = view;
                customViewCallback = callback;
                // 保持 webView 为 VISIBLE 并用纯黑全屏层覆盖，防止 WebView 隐藏后暂停 JS 执行
                fullscreenContainer.setVisibility(View.VISIBLE);
                fullscreenContainer.bringToFront();
                fullscreenContainer.addView(view, 0, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT));
                if (fullscreenToast != null) {
                    fullscreenToast.setVisibility(View.GONE);
                    fullscreenToast.bringToFront();
                }
            }

            @Override
            public void onHideCustomView() {
                if (customView == null) {
                    return;
                }
                fullscreenContainer.removeView(customView);
                customView = null;
                mainHandler.removeCallbacks(hideFullscreenToastTask);
                if (fullscreenToast != null) {
                    fullscreenToast.setVisibility(View.GONE);
                }
                fullscreenContainer.setVisibility(View.GONE);
                if (customViewCallback != null) {
                    customViewCallback.onCustomViewHidden();
                    customViewCallback = null;
                }
            }
        };
        webView.setWebChromeClient(webChromeClient);

        if (prefIpEnabled) {
            String cachedIp = prefs.getString("pref_ip", null);
            if (cachedIp != null && !cachedIp.isEmpty()) {
                // 有缓存的优选 IP：直接用它秒开，后台再刷新
                prefIp = cachedIp;
                fetchPrefIpAsync(url, null);
                loadBundledPage(url);
            } else {
                // 没缓存：先拉优选 IP（最多等约 3 秒），拿到后再加载首屏
                fetchPrefIpAsync(url, new Runnable() {
                    @Override public void run() {
                        runOnUiThread(new Runnable() {
                            @Override public void run() { loadBundledPage(url); }
                        });
                    }
                });
            }
        } else {
            loadBundledPage(url);
        }
    }

    /**
     * 当前线路打不开（主框架加载失败，或对当前线路的请求返回 5xx）时切到
     * 下一条线路重新加载。只按失败请求的 host 是不是当前线路来判断，子资源
     * 偶发失败不会误切（HTTP 错误路径也只认当前线路的 host）。切换结果只存
     * 在内存里、不写本地存储，冷启动永远从第一条线开始；三条线都失败才
     * 转到手动输入地址界面兜底。手动地址模式不参与轮换。
     */
    private void advanceLine(WebView view, String failedUrl) {
        if (customUrl || linesExhausted || failedUrl == null) return;
        String[] lines = lineUrls();
        if (lineIndex >= lines.length) return;
        String failedHost = hostOf(failedUrl);
        if (failedHost == null || !failedHost.equals(hostOf(lines[lineIndex]))) return;
        if (lineIndex + 1 < lines.length) {
            lineIndex++;
            final String next = lines[lineIndex];
            view.post(new Runnable() {
                @Override public void run() {
                    baseUrl = next;
                    fetchPrefIpAsync(next, null); // 给新线路也预热优选 IP
                    loadBundledPage(next);
                }
            });
        } else {
            linesExhausted = true;
            view.post(new Runnable() {
                @Override public void run() { showUrlSetup(); }
            });
        }
    }

    /** 后台拉 cf.090227.xyz 的优选 IP（别人测好的，不用自己测）。完成后（成功或失败）必调 onDone。 */
    private void fetchPrefIpAsync(final String url, final Runnable onDone) {
        if (url == null || !isPrefHost(hostOf(url))) { // 非优选域名不需要优选 IP
            if (onDone != null) onDone.run();
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    String isp = getSharedPreferences(PREFS, MODE_PRIVATE).getString("pref_isp", "ct");
                    if (!isp.equals("ct") && !isp.equals("cu") && !isp.equals("cmcc")) isp = "ct";
                    HttpURLConnection c = (HttpURLConnection) new URL("https://cf.090227.xyz/" + isp).openConnection();
                    c.setConnectTimeout(2500);
                    c.setReadTimeout(2500);
                    InputStream in = c.getInputStream();
                    ByteArrayOutputStream out = new ByteArrayOutputStream();
                    byte[] buf = new byte[4096];
                    int n;
                    while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                    in.close();
                    Matcher m = Pattern.compile("(\\d+\\.\\d+\\.\\d+\\.\\d+)\\s*#").matcher(out.toString("UTF-8"));
                    if (m.find()) {
                        prefIp = m.group(1);
                        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("pref_ip", prefIp).apply();
                    }
                } catch (Exception ignored) { /* 拉不到就走默认节点 */ }
                if (onDone != null) onDone.run();
            }
        }).start();
    }

    /** 只刷新优选 IP（运营商切换后下次加载生效），不重载页面。 */
    private void fetchPrefIpOnly() {
        if (baseUrl != null) fetchPrefIpAsync(baseUrl, null);
    }

    /** 拦截本地已打包资源（如 /hls.min.js），避免服务端禁用网页端时 404 或依赖外网 CDN。 */
    private WebResourceResponse interceptLocalAsset(WebResourceRequest request) {
        if (request == null || !"GET".equalsIgnoreCase(request.getMethod())) return null;
        android.net.Uri u = request.getUrl();
        if (u == null || !"/hls.min.js".equals(u.getPath())) return null;
        String host = u.getHost();
        String baseHost = hostOf(baseUrl);
        if (host != null && !host.equals(baseHost) && !isPrefHost(host)) return null;
        try {
            InputStream in = getAssets().open("hghub/hls.min.js");
            Map<String, String> headers = new LinkedHashMap<>();
            headers.put("Access-Control-Allow-Origin", "*");
            headers.put("Cache-Control", "public, max-age=86400");
            return new WebResourceResponse("application/javascript", "UTF-8", 200, "OK", headers, in);
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * 优选 IP 拦截：只拦截优选域名（三条线路的 host）的 GET 请求。
     * 用优选 IP 连 443，TLS 的 SNI 写该域名（证书校验正常），
     * HTTP 请求头 Host 也写该域名。失败返回 null 走 WebView 默认加载。
     */
    private WebResourceResponse fetchViaPrefIp(WebResourceRequest request) {
        try {
            if (!prefIpEnabled || prefIp == null || request == null) return null;
            if (!"GET".equalsIgnoreCase(request.getMethod())) return null;
            android.net.Uri u = request.getUrl();
            if (u == null || !isPrefHost(u.getHost())) return null;
            String host = u.getHost();
            String path = u.getEncodedPath() == null ? "/" : u.getEncodedPath();
            if (u.getEncodedQuery() != null) path += "?" + u.getEncodedQuery();
            SSLSocket sock = (SSLSocket) SSLSocketFactory.getDefault().createSocket(prefIp, 443);
            SSLParameters params = sock.getSSLParameters();
            params.setServerNames(Collections.singletonList(new SNIHostName(host)));
            sock.setSSLParameters(params);
            sock.setSoTimeout(15000);
            sock.startHandshake();
            StringBuilder hb = new StringBuilder();
            hb.append("GET ").append(path).append(" HTTP/1.1\r\nHost: ").append(host).append("\r\n");
            hb.append("User-Agent: ").append(appendAppSecret(PREF_IP_BASE_UA)).append("\r\n");
            hb.append("Accept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n");
            try {
                String ck = CookieManager.getInstance().getCookie("https://" + host);
                if (ck != null && !ck.isEmpty()) hb.append("Cookie: ").append(ck).append("\r\n");
            } catch (Exception ignored) {}
            hb.append("\r\n");
            sock.getOutputStream().write(hb.toString().getBytes(StandardCharsets.UTF_8));
            sock.getOutputStream().flush();
            InputStream in = sock.getInputStream();
            // 解析状态行（状态码 + reasonPhrase）
            String statusLine = readLine(in);
            if (statusLine == null || !statusLine.startsWith("HTTP/")) {
                try { sock.close(); } catch (Exception ignored) {}
                return null;
            }
            String[] statusParts = statusLine.split(" ", 3);
            int statusCode;
            try {
                if (statusParts.length < 2) {
                    try { sock.close(); } catch (Exception ignored) {}
                    return null;
                }
                statusCode = Integer.parseInt(statusParts[1].trim());
            } catch (NumberFormatException e) {
                try { sock.close(); } catch (Exception ignored) {}
                return null;
            }
            if (statusCode < 200 || statusCode >= 500) {
                try { sock.close(); } catch (Exception ignored) {}
                return null;
            }
            String reasonPhrase = (statusParts.length >= 3 && !statusParts[2].trim().isEmpty())
                    ? statusParts[2].trim()
                    : ("HTTP " + statusCode);
            // 解析并保留服务端响应头（含 Access-Control-Allow-Origin 等）
            Map<String, String> headers = new LinkedHashMap<>();
            Map<String, String> responseHeaders = new LinkedHashMap<>();
            String line;
            while ((line = readLine(in)) != null && !line.isEmpty()) {
                int i = line.indexOf(':');
                if (i > 0) {
                    String rawName = line.substring(0, i).trim();
                    String k = rawName.toLowerCase(Locale.ROOT);
                    String vv = line.substring(i + 1).trim();
                    headers.put(k, vv);
                    if ("set-cookie".equals(k)) {
                        try { CookieManager.getInstance().setCookie("https://" + host, vv); } catch (Exception ignored) {}
                    } else if (!"transfer-encoding".equals(k)
                            && !"connection".equals(k)
                            && !"keep-alive".equals(k)
                            && !"content-encoding".equals(k)) {
                        responseHeaders.put(rawName, vv);
                    }
                }
            }
            byte[] body = (statusCode == 204 || statusCode == 304) ? new byte[0] : readBody(in, headers);
            try { sock.close(); } catch (Exception ignored) {}
            responseHeaders.put("Content-Length", String.valueOf(body.length));
            String mime = "text/html";
            String charset = "UTF-8";
            String ct = headers.get("content-type");
            if (ct != null) {
                String[] parts = ct.split(";");
                if (parts.length > 0 && !parts[0].trim().isEmpty()) mime = parts[0].trim();
                for (String p : parts) {
                    p = p.trim();
                    if (p.toLowerCase(Locale.ROOT).startsWith("charset=")) charset = p.substring(8);
                }
            }
            return new WebResourceResponse(
                    mime, charset, statusCode, reasonPhrase, responseHeaders, new ByteArrayInputStream(body));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String readLine(InputStream in) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        int b;
        while ((b = in.read()) != -1) {
            if (b == '\n') break;
            if (b != '\r') out.write(b);
        }
        if (b == -1 && out.size() == 0) return null;
        return out.toString("UTF-8");
    }

    private static byte[] readBody(InputStream in, Map<String, String> headers) throws java.io.IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if ("chunked".equalsIgnoreCase(headers.get("transfer-encoding"))) {
            while (true) {
                String sizeLine = readLine(in);
                if (sizeLine == null) break;
                int size = Integer.parseInt(sizeLine.trim().split(";")[0], 16);
                if (size == 0) { readLine(in); break; }
                byte[] buf = new byte[size];
                int off = 0;
                while (off < size) { int r = in.read(buf, off, size - off); if (r == -1) break; off += r; }
                out.write(buf, 0, off);
                readLine(in);
            }
            return out.toByteArray();
        }
        String len = headers.get("content-length");
        if (len != null) {
            int total = Integer.parseInt(len.trim());
            byte[] buf = new byte[8192];
            int remain = total;
            while (remain > 0) {
                int r = in.read(buf, 0, Math.min(buf.length, remain));
                if (r == -1) break;
                out.write(buf, 0, r);
                remain -= r;
            }
            return out.toByteArray();
        }
        byte[] buf = new byte[8192];
        int r;
        while ((r = in.read(buf)) != -1) out.write(buf, 0, r);
        return out.toByteArray();
    }

    /**
     * 优先加载 APK 自带的本地页面（assets/hghub/index.html），以部署地址
     * 为 base URL，这样页面里的相对路径（/api/play、/proxy/*、/hls.min.js）
     * 仍解析到服务器；本地页面损坏或缺失时回退到直接联网加载。
     */
    private void loadBundledPage(String baseUrl) {
        try (InputStream in = getAssets().open("hghub/index.html")) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            String html = new String(out.toByteArray(), StandardCharsets.UTF_8);
            String base = baseUrl.endsWith("/") ? baseUrl : baseUrl + "/";
            webView.loadDataWithBaseURL(base, html, "text/html", "UTF-8", null);
        } catch (Exception e) {
            webView.loadUrl(baseUrl);
        }
    }

    @Override
    public void onBackPressed() {
        if (customView != null) {
            // 正在全屏播视频：调用真实 WebChromeClient 实例退出全屏
            if (webChromeClient != null) {
                webChromeClient.onHideCustomView();
            } else if (customViewCallback != null) {
                customViewCallback.onCustomViewHidden();
            }
            return;
        }
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        super.onBackPressed();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (webView != null) {
            webView.onPause();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) {
            webView.onResume();
        }
    }

    @Override
    protected void onDestroy() {
        if (webView != null) {
            webView.destroy();
        }
        super.onDestroy();
    }
}
