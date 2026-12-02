package com.sunjun.fmusic;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.net.Uri;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import androidx.core.app.ActivityCompat;

/** 设置页开关：打开后在桌面显示听歌识曲悬浮球。 */
public class FMusicRecognize {

    private final Activity activity;

    FMusicRecognize(Activity activity) {
        this.activity = activity;
    }

    @JavascriptInterface
    public boolean enabled() {
        return RecognizeService.isEnabled(activity);
    }

    @JavascriptInterface
    public String hint() {
        if (RecognizeService.isEnabled(activity) && RecognizeService.ready(activity)) return "点「听歌识曲」选出系统声音或环境声音，选好后开始听";
        if (!RecognizeService.canOverlay(activity)) return "请允许显示在其它应用上层，悬浮球才能留在桌面";
        if (!RecognizeService.listenerEnabled(activity)) return "请允许通知使用权，才能读到正在放的歌";
        return "打开后，桌面会多一个悬浮球";
    }

    @JavascriptInterface
    public void setEnabled(boolean on) {
        activity.runOnUiThread(() -> {
            if (!on) {
                RecognizeService.setEnabled(activity, false);
                RecognizeService.stop(activity);
                return;
            }
            RecognizeService.setPending(activity, true);
            if (!RecognizeService.canOverlay(activity)) {
                Intent intent = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + activity.getPackageName()));
                activity.startActivity(intent);
                return;
            }
            if (!RecognizeService.listenerEnabled(activity)) {
                Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
                activity.startActivity(intent);
                return;
            }
            if (!RecognizeService.micGranted(activity)) {
                requestMic(activity);
                return;
            }
            RecognizeService.setPending(activity, false);
            RecognizeService.setEnabled(activity, true);
            RecognizeService.start(activity);
        });
    }

    static void requestMic(Activity activity) {
        if (RecognizeService.micGranted(activity)) return;
        boolean asked = RecognizeService.micAsked(activity);
        if (asked && !ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.RECORD_AUDIO)) {
            Intent settings = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + activity.getPackageName()));
            activity.startActivity(settings);
            return;
        }
        RecognizeService.markMicAsked(activity);
        ActivityCompat.requestPermissions(activity, new String[] { Manifest.permission.RECORD_AUDIO }, 4110);
    }

    static void resume(Activity activity) {
        if (RecognizeService.isPending(activity) && RecognizeService.canOverlay(activity) && !RecognizeService.listenerEnabled(activity)) {
            activity.startActivity(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS));
            return;
        }
        RecognizeService.finishEnable(activity);
    }
}
