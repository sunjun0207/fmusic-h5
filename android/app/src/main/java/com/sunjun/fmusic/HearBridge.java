package com.sunjun.fmusic;

import android.content.Context;
import android.net.Uri;
import android.view.ViewGroup;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import java.io.InputStream;
import org.json.JSONObject;

/** 在悬浮窗里放一个看不见的页面，用它把听到的声音变成指纹。 */
class HearBridge {

    interface Listener {
        void onReady();
        void onFingerprint(int job, String fp);
        void onError(int job, String message);
    }

    private static final String HOST = "appassets.androidplatform.net";
    private static final String PAGE = "https://appassets.androidplatform.net/assets/hear/index.html";

    private final Context context;
    private final Listener listener;
    private final Object gate = new Object();
    private WebView webView;
    private boolean ready;
    private String initError;
    private int waitingJob;
    private String waiting;

    HearBridge(Context context, Listener listener) {
        this.context = context;
        this.listener = listener;
    }

    void attach(FrameLayout parent) {
        if (webView != null) return;
        webView = new WebView(context);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(false);
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                return asset(request == null ? null : request.getUrl());
            }
        });
        webView.addJavascriptInterface(this, "FMusicHear");
        webView.setAlpha(0f);
        webView.setImportantForAccessibility(WebView.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
        webView.setFocusable(false);
        parent.addView(webView, 0, new FrameLayout.LayoutParams(1, 1));
        webView.onResume();
        webView.resumeTimers();
        webView.loadUrl(PAGE);
    }

    void fingerprint(int job, String pcmBase64) {
        synchronized (gate) {
            if (initError != null) {
                listener.onError(job, initError);
                return;
            }
            if (!ready || webView == null) {
                waitingJob = job;
                waiting = pcmBase64;
                return;
            }
        }
        deliver(job, pcmBase64);
    }

    private void deliver(int job, String pcmBase64) {
        WebView view = webView;
        if (view == null) return;
        view.post(() -> {
            if (webView == null) return;
            webView.evaluateJavascript(
                "window.fmusicFingerprint&&window.fmusicFingerprint(" + job + "," + JSONObject.quote(pcmBase64) + ")",
                null
            );
        });
    }

    boolean initFailed() {
        synchronized (gate) { return initError != null; }
    }

    void destroy() {
        synchronized (gate) {
            ready = false;
            waiting = null;
        }
        if (webView == null) return;
        WebView view = webView;
        webView = null;
        view.removeJavascriptInterface("FMusicHear");
        view.stopLoading();
        if (view.getParent() instanceof ViewGroup) ((ViewGroup) view.getParent()).removeView(view);
        view.destroy();
    }

    @JavascriptInterface
    public void onReady() {
        int job;
        String pcm;
        synchronized (gate) {
            ready = true;
            job = waitingJob;
            pcm = waiting;
            waiting = null;
        }
        if (pcm != null) deliver(job, pcm);
        listener.onReady();
    }

    @JavascriptInterface
    public void onFingerprint(int job, String fp) {
        listener.onFingerprint(job, fp == null ? "" : fp);
    }

    @JavascriptInterface
    public void onError(int job, String message) {
        if (job == 0) {
            synchronized (gate) {
                initError = message == null ? "" : message;
                job = waitingJob;
                waiting = null;
            }
            if (job == 0) return;
        }
        listener.onError(job, message == null ? "" : message);
    }

    private WebResourceResponse asset(Uri uri) {
        if (uri == null || !HOST.equals(uri.getHost())) return null;
        String path = uri.getPath();
        if (path == null || !path.startsWith("/assets/")) return null;
        String name = path.substring("/assets/".length());
        if (name.contains("..") || !name.startsWith("hear/")) return null;
        try {
            InputStream input = context.getAssets().open(name);
            String mime = "text/plain";
            if (name.endsWith(".html")) mime = "text/html";
            else if (name.endsWith(".js")) mime = "text/javascript";
            else if (name.endsWith(".wasm")) mime = "application/wasm";
            return new WebResourceResponse(mime, name.endsWith(".wasm") ? null : "utf-8", input);
        } catch (Exception error) {
            return null;
        }
    }
}
