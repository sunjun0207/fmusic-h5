package com.sunjun.fmusic;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.Instrumentation;
import android.app.UiAutomation;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Rect;
import android.os.Build;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import org.junit.Test;
import org.junit.runner.RunWith;

/** Emulator integration test. Grant overlay, notification listener and RECORD_AUDIO before running. */
@RunWith(AndroidJUnit4.class)
public class AmbientRetryTest {
    private UiAutomation ui;

    @Test public void ambientRetryFromSavedCardCanCancelAndStartAgainOnDesktop() {
        Instrumentation inst = InstrumentationRegistry.getInstrumentation();
        Context ctx = inst.getTargetContext();
        assumeTrue(Build.VERSION.SDK_INT >= 33 && Build.MODEL.contains("sdk_gphone"));
        assumeTrue(RecognizeService.ready(ctx) && RecognizeService.micGranted(ctx));
        SharedPreferences prefs = RecognizeService.prefs(ctx);
        // This fixture owns the overlay and preferences on a clean emulator.
        assumeTrue(prefs.getAll().isEmpty());
        ui = inst.getUiAutomation();
        AccessibilityServiceInfo info = ui.getServiceInfo();
        int oldFlags = info.flags;
        try {
            info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;
            ui.setServiceInfo(info);
            prefs.edit().putBoolean("on", true).putString("source", "mic")
                .putString("result_title", "测试歌曲").putString("result_artist", "测试歌手").commit();
            inst.startActivitySync(new Intent(ctx, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            Rect ball = waitFor("听歌\n识曲");
            ctx.startActivity(new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            tap(ball);
            waitFor("测试歌曲");
            for (int i = 0; i < 2; i++) {
                tap(waitFor("重新识别"));
                waitFor("正在识别");
                Rect cancel = waitFor("取消识别");
                assertEquals(ball, waitFor("听歌\n识曲"));
                tap(cancel);
                waitFor("已取消");
                waitFor("重新识别");
            }
        } finally {
            ctx.stopService(new Intent(ctx, RecognizeService.class));
            prefs.edit().clear().commit();
            info.flags = oldFlags;
            ui.setServiceInfo(info);
        }
    }

    private Rect waitFor(String text) {
        long deadline = SystemClock.elapsedRealtime() + 5000;
        do {
            ui.clearCache();
            for (AccessibilityWindowInfo window : ui.getWindows()) {
                AccessibilityNodeInfo root = window.getRoot();
                if (root == null || !"com.sunjun.fmusic".contentEquals(root.getPackageName())) continue;
                for (AccessibilityNodeInfo node : root.findAccessibilityNodeInfosByText(text)) {
                    if (!text.contentEquals(node.getText() == null ? "" : node.getText()) || !node.isVisibleToUser()) continue;
                    Rect r = new Rect();
                    node.getBoundsInScreen(r);
                    if (!r.isEmpty()) return r;
                }
            }
            SystemClock.sleep(50);
        } while (SystemClock.elapsedRealtime() < deadline);
        throw new AssertionError("Overlay did not display: " + text);
    }

    private void tap(Rect r) {
        long down = SystemClock.uptimeMillis();
        for (int action : new int[]{MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP}) {
            MotionEvent event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, r.centerX(), r.centerY(), 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try { assertTrue(ui.injectInputEvent(event, true)); }
            finally { event.recycle(); }
        }
    }
}
