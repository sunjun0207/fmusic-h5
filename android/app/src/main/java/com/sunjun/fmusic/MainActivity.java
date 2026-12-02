package com.sunjun.fmusic;

import android.Manifest;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.webkit.WebView;
import androidx.activity.OnBackPressedCallback;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import com.getcapacitor.BridgeActivity;
import org.json.JSONObject;

public class MainActivity extends BridgeActivity {

    private static final int CAPTURE_REQUEST = 4111;

    private boolean hooksInstalled;
    private boolean askedNotification;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                dispatchBack();
            }
        });
        installHooks();
    }

    /** 页面里的返回先退一层。已经在首页时回到桌面，不结束进程，播放继续。 */
    private void dispatchBack() {
        if (getBridge() == null || getBridge().getWebView() == null) {
            moveTaskToBack(true);
            return;
        }
        WebView view = getBridge().getWebView();
        view.evaluateJavascript(
            "(function(){try{return !!(window.__fmusicBack&&window.__fmusicBack())}catch(e){return false}})()",
            value -> {
                if (!"true".equals(value)) moveTaskToBack(true);
            }
        );
    }

    @Override
    public void onStart() {
        super.onStart();
        installHooks();
        askNotification();
        deliverCommand(getIntent());
        FMusicRecognize.resume(this);
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        deliverCommand(intent);
    }

    private void deliverCommand(Intent intent) {
        if (intent == null) return;
        String command = intent.getStringExtra(PlaybackService.EXTRA_COMMAND);
        if (command == null || command.isEmpty()) return;
        if ("recognize-mic".equals(command)) {
            intent.removeExtra(PlaybackService.EXTRA_COMMAND);
            FMusicRecognize.requestMic(this);
            return;
        }
        if ("recognize-capture".equals(command)) {
            intent.removeExtra(PlaybackService.EXTRA_COMMAND);
            if (Build.VERSION.SDK_INT < 29) return;
            MediaProjectionManager manager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            if (manager == null) return;
            Intent capture = Build.VERSION.SDK_INT >= 34
                ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForUserChoice())
                : manager.createScreenCaptureIntent();
            startActivityForResult(capture, CAPTURE_REQUEST);
            return;
        }
        if (getBridge() == null || getBridge().getWebView() == null) return;
        intent.removeExtra(PlaybackService.EXTRA_COMMAND);
        WebView webView = getBridge().getWebView();
        String script =
            "window.__fmusicAudioEvent&&window.__fmusicAudioEvent('command',0,0," +
            JSONObject.quote(command) +
            ")";
        webView.post(() -> {
            if (Build.VERSION.SDK_INT >= 19) webView.evaluateJavascript(script, null);
        });
    }

    private void askNotification() {
        if (askedNotification || Build.VERSION.SDK_INT < 33) return;
        askedNotification = true;
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return;
        ActivityCompat.requestPermissions(this, new String[] { Manifest.permission.POST_NOTIFICATIONS }, 4108);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != CAPTURE_REQUEST) return;
        if (resultCode == RESULT_OK && data != null) {
            moveTaskToBack(true);
            RecognizeService.acceptProjection(this, resultCode, data);
            return;
        }
        RecognizeService.captureDenied(this);
        moveTaskToBack(true);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 4110) RecognizeService.finishEnable(this);
    }

    @Override
    public void onPause() {
        super.onPause();
        keepWebViewRunning();
    }

    @Override
    public void onStop() {
        super.onStop();
        keepWebViewRunning();
    }

    private void keepWebViewRunning() {
        if (getBridge() == null || getBridge().getWebView() == null) return;
        WebView webView = getBridge().getWebView();
        if (Build.VERSION.SDK_INT >= 26) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false);
        }
        webView.onResume();
        webView.resumeTimers();
    }

    private void installHooks() {
        if (getBridge() == null || getBridge().getWebView() == null) return;
        WebView webView = getBridge().getWebView();
        getBridge().setWebViewClient(new FMusicWebViewClient(getBridge()));
        if (hooksInstalled) return;
        webView.addJavascriptInterface(new FMusicNet(webView), "FMusicNet");
        webView.addJavascriptInterface(new DownloadBridge(this), "FMusicDownload");
        webView.addJavascriptInterface(new ScreenBridge(this, webView), "FMusicScreen");
        webView.addJavascriptInterface(new FMusicAudio(this, webView), "FMusicAudio");
        webView.addJavascriptInterface(new FMusicRecognize(this), "FMusicRecognize");
        hooksInstalled = true;
    }
}
