package com.sunjun.fmusic;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ResultReceiver;

/** Only opened by an explicit ambient listen when microphone access needs a visible Activity. */
public final class AmbientMicActivity extends Activity {
    static final String ACTION_READY = "com.sunjun.fmusic.AMBIENT_MIC_READY";
    static final String JOB = "ambient_job", ACK = "ambient_ack";
    private boolean asked, denied, sent;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        asked = state != null && state.getBoolean("asked");
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("asked", asked);
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (!focused || sent || isFinishing()) return;
        if (RecognizeService.micGranted(this) || denied || Build.VERSION.SDK_INT < 23) {
            deliver();
        } else if (!asked) {
            asked = true;
            RecognizeService.markMicAsked(this);
            requestPermissions(new String[]{Manifest.permission.RECORD_AUDIO}, 1);
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] results) {
        super.onRequestPermissionsResult(code, permissions, results);
        if (code != 1) return;
        denied = results.length == 0 || results[0] != PackageManager.PERMISSION_GRANTED;
        if (denied || hasWindowFocus()) deliver();
    }

    private void deliver() {
        if (sent) return;
        sent = true;
        Intent resume = new Intent(this, RecognizeService.class).setAction(ACTION_READY)
            .putExtra(JOB, getIntent().getIntExtra(JOB, -1))
            .putExtra(ACK, new ResultReceiver(new Handler(Looper.getMainLooper())) {
                @Override protected void onReceiveResult(int code, Bundle data) { finish(); }
            });
        // Stay visible until the service has actually acquired the while-in-use microphone type.
        try {
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(resume);
            else startService(resume);
        } catch (RuntimeException e) {
            finish();
        }
    }
}
