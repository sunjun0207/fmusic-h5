package com.sunjun.fmusic;

import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.MediaMetadata;
import android.media.MediaRecorder;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Base64;
import android.util.Log;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.json.JSONArray;
import org.json.JSONObject;

/** 桌面悬浮球。点一下，听几秒，认出其它应用正在放的歌。 */
public class RecognizeService extends Service {

    private static final String PREF = "fmusic_recognize";
    private static final String KEY_ON = "on";
    private static final String KEY_PENDING = "pending";
    private static final String KEY_MIC_ASKED = "mic_asked";
    private static final String KEY_X = "x";
    private static final String KEY_Y = "y";
    private static final String KEY_SOURCE = "source";
    private static final String KEY_RESULT_TITLE = "result_title";
    private static final String KEY_RESULT_ARTIST = "result_artist";
    private static final String KEY_RESULT_SUB = "result_sub";
    private static final String ACTION_STOP = "com.sunjun.fmusic.RECOGNIZE_STOP";
    private static final String ACTION_IDENTIFY = "com.sunjun.fmusic.RECOGNIZE_IDENTIFY";
    private static final String ACTION_PROJECTION = "com.sunjun.fmusic.RECOGNIZE_PROJECTION";
    private static final String ACTION_CAPTURE_DENIED = "com.sunjun.fmusic.RECOGNIZE_CAPTURE_DENIED";
    private static final String EXTRA_CODE = "projection_code";
    private static final String EXTRA_DATA = "projection_data";
    private static final String CHANNEL_ID = "fmusic-recognize";
    private static final int NOTICE_ID = 4109;
    private static final int SAMPLE_RATE = 8000;
    private static final int LISTEN_SECONDS = 6;

    private WindowManager windows;
    private LinearLayout column;
    private FrameLayout overlay;
    private WindowManager.LayoutParams params;
    private WindowManager.LayoutParams panelParams;
    private LinearLayout card;
    private TextView cardTitle;
    private TextView cardSub;
    private TextView againButton;
    private TextView playButton;
    private TextView systemButton;
    private TextView micButton;
    private LinearLayout modeRow;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Object micLock = new Object();
    private HearBridge hear;
    private String foundTitle = "";
    private String foundArtist = "";
    private String resultTitle = "";
    private String resultArtist = "";
    private String resultSub = "";
    private boolean hasResult;
    private int ballScreenX = Integer.MIN_VALUE;
    private int ballScreenY = Integer.MIN_VALUE;
    private Heard listeningFrom;
    private String noticeText = "点悬浮球，选出听法后再听几秒";
    private volatile int activeJob = (int) SystemClock.elapsedRealtime();
    private volatile boolean lastQuiet;
    private boolean listening;
    private boolean playbackHeld;
    private boolean micRecoveryTried;
    private int waitingMicJob = -1;
    private Runnable watchdog;
    private boolean micForeground;
    private boolean systemSource;
    private boolean modesOpen;
    private boolean projectionType;
    private boolean pendingListen;
    private volatile MediaProjection projection;

    static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREF, MODE_PRIVATE);
    }

    static boolean isEnabled(Context context) {
        return prefs(context).getBoolean(KEY_ON, false);
    }

    static void setEnabled(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_ON, on).apply();
    }

    static boolean isPending(Context context) {
        return prefs(context).getBoolean(KEY_PENDING, false);
    }

    static void setPending(Context context, boolean pending) {
        prefs(context).edit().putBoolean(KEY_PENDING, pending).apply();
    }

    static boolean micGranted(Context context) {
        return ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
    }

    static boolean micAsked(Context context) {
        return prefs(context).getBoolean(KEY_MIC_ASKED, false);
    }

    static void markMicAsked(Context context) {
        prefs(context).edit().putBoolean(KEY_MIC_ASKED, true).apply();
    }

    static boolean canOverlay(Context context) {
        if (Build.VERSION.SDK_INT < 23) return true;
        return Settings.canDrawOverlays(context);
    }

    static boolean listenerEnabled(Context context) {
        String flat = Settings.Secure.getString(context.getContentResolver(), "enabled_notification_listeners");
        if (flat == null || flat.isEmpty()) return false;
        String mine = new ComponentName(context, NowPlayingListener.class).flattenToString();
        return flat.contains(mine);
    }

    static boolean ready(Context context) {
        return canOverlay(context) && listenerEnabled(context);
    }

    static void finishEnable(Context context) {
        boolean pending = prefs(context).getBoolean(KEY_PENDING, false);
        boolean on = isEnabled(context);
        if (!ready(context)) {
            if (on) {
                setEnabled(context, false);
                stop(context);
            }
            return;
        }
        if (!on && !pending) return;
        setPending(context, false);
        setEnabled(context, true);
        start(context);
    }

    static void start(Context context) {
        Intent intent = new Intent(context, RecognizeService.class);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
        else context.startService(intent);
    }

    static void stop(Context context) {
        context.stopService(new Intent(context, RecognizeService.class));
    }

    static void acceptProjection(Context context, int code, Intent data) {
        Intent intent = new Intent(context, RecognizeService.class).setAction(ACTION_PROJECTION);
        intent.putExtra(EXTRA_CODE, code);
        intent.putExtra(EXTRA_DATA, data);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
        else context.startService(intent);
    }

    static void captureDenied(Context context) {
        Intent intent = new Intent(context, RecognizeService.class).setAction(ACTION_CAPTURE_DENIED);
        context.startService(intent);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (AmbientMicActivity.ACTION_READY.equals(action)) {
            int job = intent.getIntExtra(AmbientMicActivity.JOB, -1);
            ResultReceiver ack = intent.getParcelableExtra(AmbientMicActivity.ACK);
            try {
                if (isActive(job) && !systemSource && waitingMicJob == job) {
                    waitingMicJob = -1;
                    if (!micGranted(this)) micFailed(job, true);
                    else if (promoteMicrophone()) startSampling(job, false);
                    else micFailed(job, false);
                } else if (overlay == null) {
                    stopSelf(startId);
                }
            } finally {
                if (ack != null) ack.send(0, null);
            }
            return isEnabled(this) ? START_STICKY : START_NOT_STICKY;
        }
        systemSource = "system".equals(prefs(this).getString(KEY_SOURCE, "mic"));
        if (ACTION_STOP.equals(action)) {
            setEnabled(this, false);
            setPending(this, false);
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_PROJECTION.equals(action)) {
            projectionType = true;
            showForeground(false);
            boolean accepted = takeProjection(intent);
            if (!isEnabled(this) || !ready(this)) {
                stopSelf();
                return START_NOT_STICKY;
            }
            showBall();
            paintModes();
            if (!accepted) {
                pendingListen = false;
                Toast.makeText(getApplicationContext(), "未允许录制，可改听环境声音", Toast.LENGTH_SHORT).show();
                publishNotice("未允许录制系统声音");
                return START_STICKY;
            }
            if (pendingListen) {
                pendingListen = false;
                identify(false);
            } else {
                publishNotice("点悬浮球，再选一种听法");
            }
            return START_STICKY;
        }
        if (ACTION_CAPTURE_DENIED.equals(action)) {
            pendingListen = false;
            showForeground(false);
            showBall();
            if (card != null) card.setVisibility(View.GONE);
            placeAroundBall();
            Toast.makeText(getApplicationContext(), "未允许录制，可改听环境声音", Toast.LENGTH_SHORT).show();
            publishNotice("未允许录制系统声音");
            return START_STICKY;
        }
        boolean identify = ACTION_IDENTIFY.equals(action);
        showForeground(micForeground && listening);
        if (!isEnabled(this) || !ready(this)) {
            stopSelf();
            return START_NOT_STICKY;
        }
        showBall();
        if (identify) identify(true);
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        activeJob++;
        pendingListen = false;
        handler.removeCallbacksAndMessages(null);
        if (hear != null) hear.destroy();
        hear = null;
        releaseProjection();
        releasePlaybackHold();
        removeOverlay();
        super.onDestroy();
    }

    private void showForeground(boolean withMic) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "听歌识曲", NotificationManager.IMPORTANCE_LOW);
            channel.setDescription("桌面悬浮球");
            NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (manager != null) manager.createNotificationChannel(channel);
        }
        Notification notice = buildNotice();
        micForeground = withMic && micGranted(this);
        if (Build.VERSION.SDK_INT >= 29) {
            int type = 0;
            if (Build.VERSION.SDK_INT >= 34) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE;
            if (micForeground && Build.VERSION.SDK_INT >= 30) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
            if (projectionType) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
            try {
                if (type != 0) startForeground(NOTICE_ID, notice, type);
                else startForeground(NOTICE_ID, notice);
                return;
            } catch (Exception error) {
                Log.w("FMusicRecognize", "Foreground service type unavailable (mic=" + withMic + ")", error);
                micForeground = false;
                projectionType = false;
                if (Build.VERSION.SDK_INT >= 34) startForeground(NOTICE_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
                else startForeground(NOTICE_ID, notice);
                return;
            }
        }
        startForeground(NOTICE_ID, notice);
    }

    private void publishNotice(String text) {
        noticeText = text;
        Notification notice = buildNotice();
        NotificationManager manager = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (manager != null) manager.notify(NOTICE_ID, notice);
    }

    private Notification buildNotice() {
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        Intent stop = new Intent(this, RecognizeService.class).setAction(ACTION_STOP);
        Intent again = new Intent(this, RecognizeService.class).setAction(ACTION_IDENTIFY);
        PendingIntent stopIntent = PendingIntent.getService(this, 7, stop, flags);
        PendingIntent againIntent = PendingIntent.getService(this, 8, again, flags);
        boolean canPlay = songLike(foundTitle);
        PendingIntent playPending = canPlay ? PendingIntent.getActivity(this, 9, playIntent(), flags) : null;
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_music)
            .setContentTitle("听歌识曲")
            .setContentText(noticeText)
            .setStyle(new NotificationCompat.BigTextStyle().bigText(noticeText))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setColor(0xFFA56A2C)
            .setContentIntent(canPlay ? playPending : againIntent)
            .addAction(0, "重新识别", againIntent);
        if (canPlay) builder.addAction(0, "播放", playPending);
        builder.addAction(0, "关闭", stopIntent);
        return builder.build();
    }

    private void showBall() {
        if (overlay != null) return;
        windows = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (windows == null) return;
        int type = Build.VERSION.SDK_INT >= 26
            ? WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            : WindowManager.LayoutParams.TYPE_PHONE;
        params = new WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.TRANSLUCENT
        );
        params.width = params.height = ballSize();
        params.gravity = Gravity.TOP | Gravity.LEFT;
        panelParams = new WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT, type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT);
        panelParams.gravity = params.gravity;
        int width = screenWidth();
        if (prefs(this).contains(KEY_X)) {
            params.x = prefs(this).getInt(KEY_X, 0);
            params.y = prefs(this).getInt(KEY_Y, dp(180));
        } else {
            params.x = Math.max(0, width - dp(62));
            params.y = dp(180);
        }
        // Also recover coordinates persisted by older builds outside the current display.
        ballScreenX = params.x = Math.max(edgePeek() - ballSize(), Math.min(width - edgePeek(), params.x));
        ballScreenY = params.y = Math.max(dp(8), Math.min(screenHeight() - ballSize() - dp(8), params.y));
        loadResult();

        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setGravity(Gravity.END);

        card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setVisibility(View.GONE);
        GradientDrawable cardBg = new GradientDrawable();
        cardBg.setColor(Color.parseColor("#F6F0E4"));
        cardBg.setCornerRadius(dp(16));
        card.setBackground(cardBg);
        card.setPadding(dp(14), dp(12), dp(14), dp(12));
        LinearLayout.LayoutParams cardParams = new LinearLayout.LayoutParams(dp(268), LinearLayout.LayoutParams.WRAP_CONTENT);
        cardParams.bottomMargin = dp(8);
        card.setLayoutParams(cardParams);

        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        cardTitle = label(16, "#2C261C", true);
        cardTitle.setMaxLines(4);
        LinearLayout.LayoutParams titleParams = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        titleParams.rightMargin = dp(8);
        cardTitle.setLayoutParams(titleParams);
        TextView closeButton = label(13, "#7A4C1C", true);
        closeButton.setText("关闭");
        closeButton.setPadding(dp(8), dp(2), 0, dp(2));
        closeButton.setOnClickListener(view -> dismissCard());
        head.addView(cardTitle);
        head.addView(closeButton);
        card.addView(head);
        cardSub = label(13, "#6E6254", false);
        cardSub.setMaxLines(3);
        cardSub.setLineSpacing(dp(2), 1f);
        LinearLayout.LayoutParams subParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        );
        subParams.topMargin = dp(4);
        cardSub.setLayoutParams(subParams);
        card.addView(cardSub);
        againButton = actionButton("重新识别", "#7A4C1C", "#E2B56A");
        againButton.setClickable(true);
        againButton.setOnClickListener(view -> onAgain());
        card.addView(againButton);
        playButton = actionButton("用碎冰音乐播放", "#F6F0E4", "#7A4C1C");
        playButton.setOnClickListener(view -> openSong());
        card.addView(playButton);
        column.addView(card);

        modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setGravity(Gravity.END);
        modeRow.setVisibility(View.GONE);
        LinearLayout.LayoutParams modeRowParams = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        );
        modeRowParams.bottomMargin = dp(4);
        modeRow.setLayoutParams(modeRowParams);
        systemButton = modeChip("系统声音");
        micButton = modeChip("环境声音");
        LinearLayout.LayoutParams gap = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        );
        gap.leftMargin = dp(6);
        micButton.setLayoutParams(gap);
        systemButton.setOnClickListener(view -> onModeClick(true));
        micButton.setOnClickListener(view -> onModeClick(false));
        modeRow.addView(systemButton);
        modeRow.addView(micButton);
        column.addView(modeRow);
        paintModes();

        TextView ball = new TextView(this);
        ball.setText("听歌\n识曲");
        ball.setGravity(Gravity.CENTER);
        ball.setTextColor(Color.WHITE);
        ball.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10);
        ball.setTypeface(Typeface.DEFAULT_BOLD);
        ball.setIncludeFontPadding(false);
        ball.setLineSpacing(dp(1), 1f);
        GradientDrawable circle = new GradientDrawable();
        circle.setShape(GradientDrawable.OVAL);
        circle.setColor(Color.parseColor("#A56A2C"));
        ball.setBackground(circle);
        int size = ballSize();
        ball.setLayoutParams(new FrameLayout.LayoutParams(size, size));
        if (Build.VERSION.SDK_INT >= 21) ball.setElevation(dp(6));
        ball.setOnTouchListener(new BallTouch());
        overlay = new FrameLayout(this);
        overlay.addView(ball);
        try {
            windows.addView(overlay, params);
        } catch (Exception error) {
            overlay = null;
            column = null;
            setEnabled(this, false);
            stopSelf();
        }
    }

    private void onAgain() {
        if (listening) {
            cancelListen();
            return;
        }
        identify(false);
    }

    private void paintAgain() {
        if (againButton == null) return;
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(12));
        if (listening) {
            againButton.setText("取消识别");
            againButton.setTextColor(Color.parseColor("#7A4C1C"));
            background.setColor(Color.parseColor("#F6F0E4"));
            background.setStroke(dp(1), Color.parseColor("#A56A2C"));
        } else {
            againButton.setText("重新识别");
            againButton.setTextColor(Color.parseColor("#7A4C1C"));
            background.setColor(Color.parseColor("#E2B56A"));
        }
        againButton.setBackground(background);
    }

    private void cancelListen() {
        if (!listening) return;
        activeJob++;
        listening = false;
        releasePlaybackHold();
        publishNotice("点悬浮球，选出听法后再听几秒");
        showForeground(false);
        showCard("已取消", "可以再点重新识别", false);
    }

    private void dismissCard() {
        if (listening) {
            activeJob++;
            listening = false;
            releasePlaybackHold();
            publishNotice("点悬浮球，选出听法后再听几秒");
            showForeground(false);
        }
        handler.removeCallbacks(hideCard);
        if (card != null) card.setVisibility(View.GONE);
        placeAroundBall();
    }

    private TextView actionButton(String text, String textColor, String fill) {
        TextView view = label(14, textColor, true);
        view.setText(text);
        view.setGravity(Gravity.CENTER);
        view.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(12));
        background.setColor(Color.parseColor(fill));
        view.setBackground(background);
        LinearLayout.LayoutParams layout = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        );
        layout.topMargin = dp(8);
        view.setLayoutParams(layout);
        return view;
    }

    private TextView label(int sp, String color, boolean bold) {
        TextView view = new TextView(this);
        view.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        view.setTextColor(Color.parseColor(color));
        if (bold) view.setTypeface(Typeface.DEFAULT_BOLD);
        return view;
    }

    private void removeOverlay() {
        if (column != null && column.getParent() != null && windows != null) {
            windows.removeViewImmediate(column);
        }
        if (overlay != null && windows != null) {
            try {
                windows.removeView(overlay);
            } catch (Exception ignored) {}
        }
        overlay = null;
        column = null;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void identify(boolean fromNotification) {
        if (card == null) return;
        if (listening) {
            if (fromNotification) Toast.makeText(getApplicationContext(), "正在听，请稍等几秒", Toast.LENGTH_SHORT).show();
            return;
        }
        final boolean system = systemSource;
        if (system && (Build.VERSION.SDK_INT < 29 || projection == null)) {
            listening = false;
            paintAgain();
            pendingListen = Build.VERSION.SDK_INT >= 29;
            if (pendingListen) askCapture();
            else {
                Toast.makeText(getApplicationContext(), "这个系统版本只能听环境声音", Toast.LENGTH_SHORT).show();
                publishNotice("这个系统版本只能听环境声音");
            }
            return;
        }
        final int job = ++activeJob;
        listening = true;
        micRecoveryTried = false;
        listeningFrom = null;
        foundTitle = "";
        foundArtist = "";
        lastQuiet = false;
        handler.removeCallbacks(hideCard);
        showListeningCard(system);
        noticeText = system ? "正在听系统声音" : "正在听环境声音";
        // The retry/cancel controls must be laid out and drawn before WebView/recorder startup.
        Choreographer.getInstance().postFrameCallback(frameTime -> handler.post(() -> {
            if (!isActive(job)) return;
            if (!system && (!micGranted(this) || !promoteMicrophone())) recoverMicrophone(job);
            else startSampling(job, system);
        }));
    }

    private boolean isActive(int job) { return listening && activeJob == job; }

    private void armWatchdog(int job, long delay, Runnable onTimeout) {
        if (watchdog != null) handler.removeCallbacks(watchdog);
        watchdog = () -> { if (isActive(job)) onTimeout.run(); };
        handler.postDelayed(watchdog, delay);
    }

    private void showListeningCard(boolean system) {
        showCard("正在识别", system ? "正在听系统里正在放的声音" : "请把手机外放，听几秒", false);
    }

    private boolean promoteMicrophone() {
        showForeground(true);
        return micForeground;
    }

    private void recoverMicrophone(int job) {
        if (!isActive(job)) return;
        if (micRecoveryTried) { micFailed(job, !micGranted(this)); return; }
        micRecoveryTried = true;
        waitingMicJob = job;
        try {
            startActivity(new Intent(this, AmbientMicActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra(AmbientMicActivity.JOB, job));
            armWatchdog(job, 60000, () -> micFailed(job, !micGranted(this)));
        } catch (RuntimeException error) {
            Log.w("FMusicRecognize", "Cannot activate microphone from overlay", error);
            micFailed(job, !micGranted(this));
        }
    }

    private void micFailed(int job, boolean permissionMissing) {
        if (!isActive(job)) return;
        activeJob++;
        listening = false;
        releasePlaybackHold();
        String title = permissionMissing ? "需要麦克风权限" : "麦克风未能录音";
        noticeText = title;
        showForeground(false);
        showCard(title, permissionMissing ? "请在碎冰音乐的应用权限中允许麦克风，再点重新识别"
            : "请检查系统麦克风开关及占用情况，再点重新识别", false);
    }

    private void releasePlaybackHold() {
        if (!playbackHeld) return;
        playbackHeld = false;
        PlaybackService.releaseRecognizeHold();
    }

    private void startSampling(int job, boolean system) {
        if (!isActive(job)) return;
        if (system) showForeground(false);
        armWatchdog(job, 20000, () -> finishJob(job, system ? scan() : null, null, false));
        if (hear != null && hear.initFailed()) {
            hear.destroy();
            hear = null;
        }
        ensureHear();
        PlaybackService.holdForRecognize();
        playbackHeld = true;
        new Thread(() -> hearJob(job, system), "fmusic-hear").start();
    }

    private void hearJob(int job, boolean system) {
        Heard heard = system ? scan() : null;
        float[] samples = null;
        boolean micBlocked = false;
        synchronized (micLock) {
            if (activeJob != job) return;
            lastQuiet = false;
            try {
                samples = system ? recordPlayback(job) : recordMic(job);
            } catch (SecurityException error) {
                micBlocked = true;
            } catch (Exception error) {
                Log.w("FMusicRecognize", "AudioRecord did not supply a recognition sample", error);
                samples = null;
            }
        }
        float[] heardSamples = samples;
        boolean blocked = micBlocked;
        handler.post(() -> {
            if (!isActive(job)) return;
            listeningFrom = heard;
            showForeground(false);
            releasePlaybackHold();
            if (blocked || heardSamples == null) {
                if (!system) recoverMicrophone(job);
                else finishJob(job, heard, null, blocked);
                return;
            }
            if (hear == null) {
                finishJob(job, heard, null, false);
                return;
            }
            hear.fingerprint(job, floatsToBase64(heardSamples));
        });
    }

    private void ensureHear() {
        if (hear != null || overlay == null) return;
        hear = new HearBridge(this, new HearBridge.Listener() {
            @Override
            public void onReady() {
            }

            @Override
            public void onFingerprint(int job, String fp) {
                handler.post(() -> matchFingerprint(job, fp));
            }

            @Override
            public void onError(int job, String message) {
                handler.post(() -> {
                    if (isActive(job)) finishJob(job, systemSource ? scan() : null, null, false);
                });
            }
        });
        hear.attach(overlay);
    }

    private void matchFingerprint(int job, String fp) {
        if (!isActive(job)) return;
        if (fp == null || fp.length() < 20) {
            finishJob(job, systemSource ? scan() : null, null, false);
            return;
        }
        new Thread(() -> {
            String title = "";
            String artist = "";
            try {
                JSONObject song = requestMatch(fp);
                if (song != null) {
                    title = fullerTitle(song);
                    artist = artistOf(song);
                }
            } catch (Exception ignored) {
                title = "";
            }
            String foundName = title;
            String foundBy = artist;
            handler.post(() -> {
                if (activeJob != job) return;
                if (!songLike(foundName)) {
                    finishJob(job, systemSource ? scan() : null, null, false);
                    return;
                }
                foundTitle = foundName;
                foundArtist = foundBy;
                finishJob(job, null, foundName, false);
            });
        }, "fmusic-match").start();
    }

    private JSONObject requestMatch(String fp) throws Exception {
        String body = "sessionId=" + URLEncoder.encode(UUID.randomUUID().toString(), "UTF-8")
            + "&algorithmCode=shazam_v2&duration=6&times=2&decrypt=1&rawdata="
            + URLEncoder.encode(fp, "UTF-8");
        HttpURLConnection conn = (HttpURLConnection) new URL("https://interface.music.163.com/api/music/audio/match").openConnection();
        conn.setConnectTimeout(12000);
        conn.setReadTimeout(12000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8");
        conn.setRequestProperty("User-Agent", "Mozilla/5.0");
        conn.setRequestProperty("Origin", "https://music.163.com");
        conn.setRequestProperty("Referer", "https://music.163.com/");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(bytes.length);
        OutputStream output = conn.getOutputStream();
        output.write(bytes);
        output.close();
        InputStream input = conn.getResponseCode() >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String text = readAll(input);
        conn.disconnect();
        JSONObject root = new JSONObject(text);
        JSONObject data = root.optJSONObject("data");
        if (data == null) return null;
        JSONArray result = data.optJSONArray("result");
        if (result == null || result.length() == 0) return null;
        JSONObject first = result.optJSONObject(0);
        if (first == null) return null;
        JSONObject song = first.optJSONObject("song");
        if (song == null) song = first;
        long id = song.optLong("id", first.optLong("songId", 0));
        if (id > 0) {
            JSONObject detail = fetchSong(id);
            if (detail != null) return detail;
        }
        return song;
    }

    private JSONObject fetchSong(long id) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL("https://music.163.com/api/song/detail/?id=" + id + "&ids=%5B" + id + "%5D").openConnection();
            conn.setConnectTimeout(4000);
            conn.setReadTimeout(4000);
            conn.setRequestProperty("Referer", "https://music.163.com/");
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (conn.getResponseCode() >= 400) return null;
            JSONObject root = new JSONObject(readAll(conn.getInputStream()));
            JSONArray songs = root.optJSONArray("songs");
            if (songs == null || songs.length() == 0) return null;
            return songs.optJSONObject(0);
        } catch (Exception ignored) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static String fullerTitle(JSONObject song) {
        String name = polishTitle(firstText(song, "name", "songName"));
        String alias = polishTitle(longestAlias(song));
        if (!songLike(name)) return songLike(alias) ? alias : "";
        if (!songLike(alias) || junkAlias(alias)) return name;
        String base = stripParen(name);
        String aliasBase = stripParen(alias);
        if (aliasBase.length() > base.length() && (base.isEmpty() || aliasBase.contains(base))) return polishTitle(alias);
        if (!compact(name).contains(compact(alias))) return polishTitle(name + "（" + alias + "）");
        return name;
    }

    private static String longestAlias(JSONObject song) {
        String best = "";
        best = longer(best, firstText(song, "transName", "alias"));
        best = longer(best, longestIn(song.optJSONArray("alia")));
        best = longer(best, longestIn(song.optJSONArray("alias")));
        best = longer(best, longestIn(song.optJSONArray("transNames")));
        return best;
    }

    private static String longestIn(JSONArray list) {
        if (list == null) return "";
        String best = "";
        for (int i = 0; i < list.length(); i++) {
            Object value = list.opt(i);
            if (!(value instanceof String) && !(value instanceof JSONObject)) continue;
            String text = value instanceof JSONObject ? clean(((JSONObject) value).optString("name")) : clean((String) value);
            text = polishTitle(text);
            if (junkAlias(text)) continue;
            best = longer(best, text);
        }
        return best;
    }

    private static String longer(String current, String next) {
        if (!songLike(next)) return current;
        return next.length() > current.length() ? next : current;
    }

    private static String firstText(JSONObject song, String... keys) {
        if (song == null) return "";
        for (String key : keys) {
            if (song.isNull(key)) continue;
            Object value = song.opt(key);
            if (!(value instanceof String)) continue;
            String text = polishTitle(clean((String) value));
            if (songLike(text) && !junkAlias(text)) return text;
        }
        return "";
    }

    /** 别名如果是 ["cover"] 这种数组原文，不能拼进歌名。 */
    private static boolean junkAlias(String text) {
        String plain = compact(text);
        if (plain.isEmpty()) return true;
        if (text.indexOf('[') >= 0 || text.indexOf(']') >= 0 || text.indexOf('{') >= 0 || text.indexOf('}') >= 0) return true;
        if (text.indexOf('\'') >= 0 || text.indexOf('"') >= 0) return true;
        return "cover".equals(plain) || "remix".equals(plain) || "null".equals(plain);
    }

    private static String polishTitle(String text) {
        String next = clean(text);
        String previous;
        do {
            previous = next;
            next = next.replaceAll("(?i)[（(]\\s*\\[[^\\[\\]]{0,40}\\]\\s*[）)]", "");
            next = next.replaceAll("(?i)\\['[^']{0,40}'\\]", "");
            next = next.replaceAll("(?i)\\[\\\"[^\\\"]{0,40}\\\"\\]", "");
            next = next.replaceAll("(?i)[（(]\\s*['\\\"]?\\s*cover\\s*['\\\"]?\\s*[）)]", "");
            next = next.replaceAll("\\s{2,}", " ").trim();
        } while (!next.equals(previous));
        return next;
    }

    private static String stripParen(String text) {
        return clean(text).replaceAll("[（(][^）)]*[）)]", "").trim();
    }

    private static String compact(String text) {
        return clean(text).replace(" ", "").toLowerCase();
    }

    private static String readAll(InputStream input) throws Exception {
        if (input == null) return "";
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int count;
        while ((count = input.read(buffer)) >= 0) output.write(buffer, 0, count);
        input.close();
        return output.toString("UTF-8");
    }

    private static String artistOf(JSONObject song) {
        String joined = joinNames(song.optJSONArray("artists"));
        if (joined.isEmpty()) joined = joinNames(song.optJSONArray("ar"));
        if (!joined.isEmpty()) return joined;
        String single = clean(song.optString("artistName"));
        if (songLike(single)) return single;
        JSONObject artist = song.optJSONObject("artist");
        return artist == null ? "" : clean(artist.optString("name"));
    }

    private static String joinNames(JSONArray artists) {
        if (artists == null) return "";
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < artists.length() && i < 3; i++) {
            Object value = artists.opt(i);
            String name = value instanceof JSONObject ? clean(((JSONObject) value).optString("name")) : clean(String.valueOf(value));
            if (!songLike(name)) continue;
            if (out.length() > 0) out.append('、');
            out.append(name);
        }
        return out.toString();
    }

    private float[] recordMic(int job) {
        int[] rateBox = new int[1];
        int[] bufBox = new int[1];
        AudioRecord mic = openMic(rateBox, bufBox);
        if (mic == null) return null;
        return readSamples(mic, rateBox[0], bufBox[0], job, false);
    }

    private AudioRecord openMic(int[] rateBox, int[] bufBox) {
        int[] rates = new int[] { 48000, 44100 };
        for (int rate : rates) {
            int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) continue;
            int buf = Math.max(min, rate / 5);
            AudioRecord mic = new AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, buf * 2);
            if (mic.getState() == AudioRecord.STATE_INITIALIZED) {
                rateBox[0] = rate;
                bufBox[0] = buf;
                return mic;
            }
            mic.release();
        }
        return null;
    }

    private float[] recordPlayback(int job) {
        if (Build.VERSION.SDK_INT < 29 || projection == null) {
            lastQuiet = true;
            return null;
        }
        int[] rates = new int[] { 48000, 44100 };
        for (int rate : rates) {
            int min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            if (min <= 0) continue;
            int buf = Math.max(min, rate / 5);
            AudioPlaybackCaptureConfiguration config = new AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build();
            AudioFormat format = new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .build();
            AudioRecord mic = new AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(buf * 2)
                .setAudioPlaybackCaptureConfig(config)
                .build();
            if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                mic.release();
                continue;
            }
            return readSamples(mic, rate, buf, job, true);
        }
        lastQuiet = true;
        return null;
    }

    private float[] readSamples(AudioRecord mic, int rate, int buf, int job, boolean system) {
        int need = rate * LISTEN_SECONDS;
        short[] pcm = new short[need];
        int got = 0;
        try {
            mic.startRecording();
            if (mic.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) return null;
            long deadline = SystemClock.elapsedRealtime() + 9000;
            while (got < need && activeJob == job && SystemClock.elapsedRealtime() < deadline) {
                int count = mic.read(pcm, got, Math.min(need - got, buf));
                if (count < 0) break;
                got += count;
            }
        } finally {
            try {
                mic.stop();
            } catch (Exception ignored) {}
            mic.release();
        }
        if (system && quiet(pcm, got)) {
            lastQuiet = true;
            return null;
        }
        if (activeJob != job || got < rate * 2) return null;
        int outCount = SAMPLE_RATE * LISTEN_SECONDS;
        float[] out = new float[outCount];
        double step = rate / (double) SAMPLE_RATE;
        for (int i = 0; i < outCount; i++) {
            double pos = i * step;
            int left = (int) pos;
            if (left >= got) break;
            int right = Math.min(left + 1, got - 1);
            float frac = (float) (pos - left);
            float a = pcm[left] / 32768f;
            float b = pcm[right] / 32768f;
            out[i] = a + (b - a) * frac;
        }
        return out;
    }

    private static boolean quiet(short[] pcm, int got) {
        if (got <= 0) return true;
        long sum = 0;
        int step = Math.max(1, got / 4000);
        int count = 0;
        for (int i = 0; i < got; i += step) {
            int value = pcm[i];
            sum += (long) value * value;
            count++;
        }
        return count == 0 || sum / count < 80L * 80L;
    }

    private static String floatsToBase64(float[] pcm) {
        ByteBuffer buffer = ByteBuffer.allocate(pcm.length * 4).order(ByteOrder.LITTLE_ENDIAN);
        for (float value : pcm) buffer.putFloat(value);
        return Base64.encodeToString(buffer.array(), Base64.NO_WRAP);
    }

    private void finishJob(int job, Heard heard, String matchedTitle, boolean micBlocked) {
        if (!isActive(job)) return;
        activeJob++; // A late match or watchdog must not finish the same attempt twice.
        listening = false;
        releasePlaybackHold();
        showForeground(false);
        if (songLike(matchedTitle)) {
            String from = listeningFrom == null || listeningFrom.app.isEmpty() ? "" : " · 来自" + listeningFrom.app;
            keepResult(matchedTitle, foundArtist, singerLine(foundArtist, from));
            return;
        }
        if (heard != null && songLike(heard.title)) {
            String from = heard.app.isEmpty() ? "" : " · 来自" + heard.app;
            keepResult(heard.title, heard.artist, singerLine(heard.artist, from));
            return;
        }
        foundTitle = "";
        foundArtist = "";
        if (systemSource && (lastQuiet || micBlocked)) {
            showCard("没有听到系统声音", "这个应用可能禁止了内录，可改听环境声音", false);
            publishNotice("没有听到系统声音，可改为环境声音再听");
            return;
        }
        showCard("没有认出这首歌", systemSource ? "再点重新识别，或改听环境声音" : "把声音开大一点，再点重新识别", false);
        publishNotice("没有认出这首歌，点这里重新听");
    }

    private boolean takeProjection(Intent intent) {
        int code = intent == null ? 0 : intent.getIntExtra(EXTRA_CODE, 0);
        Intent data = null;
        if (intent != null) {
            if (Build.VERSION.SDK_INT >= 33) data = intent.getParcelableExtra(EXTRA_DATA, Intent.class);
            else data = intent.getParcelableExtra(EXTRA_DATA);
        }
        if (code != Activity.RESULT_OK || data == null || Build.VERSION.SDK_INT < 29) {
            projectionType = false;
            showForeground(false);
            return false;
        }
        releaseProjection();
        projectionType = true;
        showForeground(false);
        try {
            MediaProjectionManager manager = (MediaProjectionManager) getSystemService(MEDIA_PROJECTION_SERVICE);
            if (manager == null) throw new IllegalStateException("projection");
            MediaProjection next = manager.getMediaProjection(code, data);
            if (next == null) throw new IllegalStateException("projection");
            next.registerCallback(new MediaProjection.Callback() {
                @Override
                public void onStop() {
                    if (projection == next) {
                        projection = null;
                        projectionType = false;
                    }
                }
            }, handler);
            projection = next;
            return true;
        } catch (Exception error) {
            projection = null;
            projectionType = false;
            showForeground(false);
            return false;
        }
    }

    private void releaseProjection() {
        MediaProjection current = projection;
        projection = null;
        projectionType = false;
        if (current == null) return;
        try {
            current.stop();
        } catch (Exception ignored) {}
    }

    private void onModeClick(boolean system) {
        modesOpen = false;
        paintModes();
        chooseSource(system);
    }

    private void openModePicker() {
        if (listening) {
            Toast.makeText(getApplicationContext(), "正在听，请稍等几秒", Toast.LENGTH_SHORT).show();
            return;
        }
        modesOpen = !modesOpen;
        paintModes();
    }

    private void chooseSource(boolean system) {
        modesOpen = false;
        if (listening) {
            activeJob++;
            listening = false;
            releasePlaybackHold();
        }
        paintModes();
        if (!system) {
            systemSource = false;
            prefs(this).edit().putString(KEY_SOURCE, "mic").apply();
            pendingListen = false;
            releaseProjection();
            showForeground(false);
            identify(false);
            return;
        }
        if (Build.VERSION.SDK_INT < 29) {
            systemSource = false;
            prefs(this).edit().putString(KEY_SOURCE, "mic").apply();
            Toast.makeText(getApplicationContext(), "这个系统版本只能听环境声音", Toast.LENGTH_SHORT).show();
            return;
        }
        systemSource = true;
        prefs(this).edit().putString(KEY_SOURCE, "system").apply();
        if (projection == null) {
            pendingListen = true;
            askCapture();
            return;
        }
        pendingListen = false;
        identify(false);
    }

    private void askCapture() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.setAction(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(PlaybackService.EXTRA_COMMAND, "recognize-capture");
        try {
            startActivity(intent);
        } catch (Exception ignored) {}
    }

    private TextView modeChip(String text) {
        TextView view = label(11, "#7A4C1C", true);
        view.setText(text);
        view.setSingleLine(true);
        view.setPadding(dp(8), dp(4), dp(8), dp(4));
        view.setGravity(Gravity.CENTER);
        return view;
    }

    private void paintModes() {
        if (modeRow != null) modeRow.setVisibility(modesOpen ? View.VISIBLE : View.GONE);
        if (systemButton != null) systemButton.setVisibility(modesOpen ? View.VISIBLE : View.GONE);
        if (micButton != null) micButton.setVisibility(modesOpen ? View.VISIBLE : View.GONE);
        paintMode(systemButton, systemSource);
        paintMode(micButton, !systemSource);
        placeAroundBall();
    }

    private void paintMode(TextView view, boolean on) {
        if (view == null) return;
        GradientDrawable background = new GradientDrawable();
        background.setCornerRadius(dp(14));
        background.setStroke(dp(1), Color.parseColor("#A56A2C"));
        if (on) {
            background.setColor(Color.parseColor("#A56A2C"));
            view.setTextColor(Color.WHITE);
        } else {
            background.setColor(Color.parseColor("#F6F0E4"));
            view.setTextColor(Color.parseColor("#7A4C1C"));
        }
        view.setBackground(background);
    }

    private void showCard(String title, String sub, boolean canPlay) {
        if (card == null) return;
        if (ballHidden()) {
            int ball = ballSize();
            int sw = screenWidth();
            if (ballScreenX < 0) ballScreenX = dp(12);
            if (ballScreenX + ball > sw) ballScreenX = Math.max(dp(12), sw - ball - dp(12));
        }
        cardTitle.setText(title);
        cardSub.setText(sub);
        againButton.setVisibility(View.VISIBLE);
        paintAgain();
        playButton.setVisibility(canPlay ? View.VISIBLE : View.GONE);
        card.setVisibility(View.VISIBLE);
        placeAroundBall();
        handler.removeCallbacks(hideCard);
        if (!listening) handler.postDelayed(hideCard, 18000);
    }

    private void loadResult() {
        SharedPreferences stored = prefs(this);
        resultTitle = polishTitle(stored.getString(KEY_RESULT_TITLE, ""));
        resultArtist = stored.getString(KEY_RESULT_ARTIST, "");
        resultSub = stored.getString(KEY_RESULT_SUB, "");
        hasResult = songLike(resultTitle);
        if (hasResult) {
            foundTitle = resultTitle;
            foundArtist = resultArtist == null ? "" : resultArtist;
        }
    }

    private void keepResult(String title, String artist, String sub) {
        hasResult = true;
        resultTitle = title;
        resultArtist = artist == null ? "" : artist;
        resultSub = sub;
        foundTitle = title;
        foundArtist = resultArtist;
        prefs(this).edit()
            .putString(KEY_RESULT_TITLE, resultTitle)
            .putString(KEY_RESULT_ARTIST, resultArtist)
            .putString(KEY_RESULT_SUB, resultSub)
            .apply();
        showCard(title, sub, true);
        publishNotice(singerLine(resultArtist, ""));
    }

    private void showLastResult() {
        if (!hasResult) {
            openModePicker();
            return;
        }
        if (ballHidden()) bringBallIn();
        modesOpen = false;
        paintModes();
        foundTitle = resultTitle;
        foundArtist = resultArtist;
        showCard(resultTitle, resultSub, true);
    }

    private boolean cardOpen() {
        return card != null && card.getVisibility() == View.VISIBLE;
    }

    private final Runnable hideCard = new Runnable() {
        @Override
        public void run() {
            if (listening || card == null) return;
            card.setVisibility(View.GONE);
            placeAroundBall();
        }
    };

    private Intent playIntent() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.setAction(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        intent.putExtra(PlaybackService.EXTRA_COMMAND, "recognize\n" + foundTitle + "\n" + foundArtist);
        return intent;
    }

    private void openSong() {
        if (!songLike(foundTitle)) return;
        try {
            startActivity(playIntent());
        } catch (Exception ignored) {}
    }

    private Heard scan() {
        Heard best = new Heard();
        try {
            MediaSessionManager manager = (MediaSessionManager) getSystemService(MEDIA_SESSION_SERVICE);
            if (manager != null) {
                List<MediaController> sessions = manager.getActiveSessions(new ComponentName(this, NowPlayingListener.class));
                for (MediaController controller : sessions) {
                    if (controller == null || getPackageName().equals(controller.getPackageName())) continue;
                    Heard item = fromController(controller);
                    if (item.score > best.score) best = item;
                }
            }
        } catch (Exception ignored) {}
        for (NowPlayingListener.Clip clip : NowPlayingListener.clips) {
            if (getPackageName().equals(clip.packageName) || !songLike(clip.title)) continue;
            String app = appName(clip.packageName);
            if (clip.title.equals(app)) continue;
            Heard item = new Heard();
            item.title = clean(clip.title);
            item.artist = songLike(clip.text) && !clip.text.equals(app) ? clean(clip.text) : "";
            item.app = app;
            item.score = 60;
            if (item.score > best.score) best = item;
        }
        return best.score > 0 ? best : null;
    }

    private Heard fromController(MediaController controller) {
        Heard item = new Heard();
        item.app = appName(controller.getPackageName());
        PlaybackState state = controller.getPlaybackState();
        boolean active = false;
        boolean fresh = false;
        if (state != null) {
            int code = state.getState();
            active = code == PlaybackState.STATE_PLAYING
                || code == PlaybackState.STATE_BUFFERING
                || code == PlaybackState.STATE_CONNECTING;
            long updated = state.getLastPositionUpdateTime();
            fresh = updated > 0 && System.currentTimeMillis() - updated < 15000;
        }
        MediaMetadata metadata = controller.getMetadata();
        if (metadata != null) {
            item.title = firstSong(
                metadata.getString(MediaMetadata.METADATA_KEY_TITLE),
                metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION)
            );
            item.artist = firstSong(
                metadata.getString(MediaMetadata.METADATA_KEY_ARTIST),
                metadata.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST),
                metadata.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE)
            );
            if (item.title.equals(item.app)) item.title = "";
            if (item.artist.equals(item.app) || item.artist.equals(item.title)) item.artist = "";
        }
        if (active) item.score += 80;
        if (fresh) item.score += 25;
        if (songLike(item.title)) item.score += 50;
        if (songLike(item.artist)) item.score += 10;
        if (!songLike(item.title)) item.title = "";
        return item;
    }

    private String firstSong(String... values) {
        if (values == null) return "";
        for (String value : values) {
            String text = clean(value);
            if (songLike(text)) return text;
        }
        return "";
    }

    private String appName(String packageName) {
        try {
            PackageManager manager = getPackageManager();
            CharSequence label = manager.getApplicationLabel(manager.getApplicationInfo(packageName, 0));
            String name = label == null ? "" : label.toString().trim();
            return name.isEmpty() ? "其它应用" : name;
        } catch (Exception error) {
            return "其它应用";
        }
    }

    private static String clean(String value) {
        if (value == null) return "";
        return value.replace('\n', ' ').replace('\r', ' ').trim();
    }

    private static boolean songLike(String value) {
        String text = clean(value);
        if (text.length() < 1 || text.length() > 80) return false;
        if ("null".equalsIgnoreCase(text) || "未知".equals(text) || "未知歌曲".equals(text)) return false;
        return true;
    }

    private static String singerLine(String artist, String from) {
        String who = artist == null ? "" : artist.trim();
        if (who.isEmpty()) who = "未知";
        return "演唱者：" + who + (from == null ? "" : from);
    }

    private int screenWidth() {
        if (windows != null && Build.VERSION.SDK_INT >= 30) return windows.getCurrentWindowMetrics().getBounds().width();
        return getResources().getDisplayMetrics().widthPixels;
    }

    private int screenHeight() {
        if (windows != null && Build.VERSION.SDK_INT >= 30) return windows.getCurrentWindowMetrics().getBounds().height();
        return getResources().getDisplayMetrics().heightPixels;
    }

    private void moveOverlay() {
        if (windows == null || overlay == null || params == null) return;
        try {
            windows.updateViewLayout(overlay, params);
        } catch (Exception ignored) {}
    }

    private int ballSize() {
        return dp(50);
    }

    private int edgePeek() {
        return dp(12);
    }

    /** The ball owns a fixed-size window. Measure and position the separate panel before it is touchable. */
    private void placeAroundBall() {
        if (overlay == null || column == null || windows == null) return;
        if (params.x != ballScreenX || params.y != ballScreenY) {
            params.x = ballScreenX;
            params.y = ballScreenY;
            moveOverlay();
        }
        if (ballHidden() || (!cardOpen() && !modesOpen)) {
            if (column.getParent() != null) windows.removeViewImmediate(column);
            return;
        }
        int sw = screenWidth(), sh = screenHeight(), ball = ballSize();
        boolean opensRight = ballScreenX + ball / 2 <= sw / 2;
        column.setGravity(opensRight ? Gravity.LEFT : Gravity.RIGHT);
        column.measure(View.MeasureSpec.makeMeasureSpec(sw, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(sh, View.MeasureSpec.AT_MOST));
        int w = column.getMeasuredWidth(), h = column.getMeasuredHeight();
        int below = ballScreenY + ball + dp(4);
        panelParams.width = w;
        panelParams.height = h;
        panelParams.x = Math.max(0, Math.min(sw - w, opensRight ? ballScreenX : ballScreenX + ball - w));
        panelParams.y = ballScreenY >= h + dp(24) || sh - below < h
            ? Math.max(0, ballScreenY - h) : below;
        if (column.getParent() == null) windows.addView(column, panelParams);
        else windows.updateViewLayout(column, panelParams);
    }

    private boolean ballHidden() {
        int ball = ballSize();
        return ballScreenX < 0 || ballScreenX + ball > screenWidth();
    }

    private void bringBallIn() {
        modesOpen = false;
        if (modeRow != null) modeRow.setVisibility(View.GONE);
        if (card != null) card.setVisibility(View.GONE);
        int ball = ballSize();
        int sw = screenWidth();
        if (ballScreenX < dp(8)) ballScreenX = dp(12);
        if (ballScreenX + ball > sw - dp(8)) ballScreenX = Math.max(dp(12), sw - ball - dp(12));
        int top = dp(8);
        int maxY = Math.max(top, screenHeight() - ball - dp(8));
        if (ballScreenY < top) ballScreenY = top;
        if (ballScreenY > maxY) ballScreenY = maxY;
        placeAroundBall();
        savePosition();
    }

    /** 贴到左右边时，只留一条在屏幕里，方便再拖出来。 */
    private void settleEdge() {
        int sw = screenWidth();
        int ball = ballSize();
        int near = dp(36);
        boolean left = ballScreenX < near;
        boolean right = ballScreenX + ball > sw - near;
        if (!left && !right) {
            savePosition();
            return;
        }
        modesOpen = false;
        if (modeRow != null) modeRow.setVisibility(View.GONE);
        handler.removeCallbacks(hideCard);
        if (card != null) card.setVisibility(View.GONE);
        ballScreenX = left && !right ? edgePeek() - ball : sw - edgePeek();
        int top = dp(8);
        int maxY = Math.max(top, screenHeight() - ball - dp(8));
        if (ballScreenY < top) ballScreenY = top;
        if (ballScreenY > maxY) ballScreenY = maxY;
        placeAroundBall();
        savePosition();
    }

    private void savePosition() {
        if (ballScreenX == Integer.MIN_VALUE) return;
        prefs(this).edit().putInt(KEY_X, ballScreenX).putInt(KEY_Y, ballScreenY).apply();
    }

    private static final class Heard {
        String title = "";
        String artist = "";
        String app = "";
        int score;
    }

    private final class BallTouch implements View.OnTouchListener {
        private float downX;
        private float downY;
        private int startX;
        private int startY;
        private boolean moved;

        @Override
        public boolean onTouch(View view, MotionEvent event) {
            if (params == null || windows == null || overlay == null) return false;
            switch (event.getAction()) {
                case MotionEvent.ACTION_DOWN:
                    moved = false;
                    downX = event.getRawX();
                    downY = event.getRawY();
                    startX = ballScreenX;
                    startY = ballScreenY;
                    return true;
                case MotionEvent.ACTION_MOVE:
                    float dx = event.getRawX() - downX;
                    float dy = event.getRawY() - downY;
                    if (Math.hypot(dx, dy) > dp(16)) moved = true;
                    if (moved) {
                        int ball = ballSize();
                        int peek = edgePeek();
                        int minX = peek - ball;
                        int maxX = screenWidth() - peek;
                        int minY = dp(8);
                        int maxY = Math.max(minY, screenHeight() - ball - dp(8));
                        ballScreenX = Math.max(minX, Math.min(maxX, startX + Math.round(dx)));
                        ballScreenY = Math.max(minY, Math.min(maxY, startY + Math.round(dy)));
                        placeAroundBall();
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    if (moved) settleEdge();
                    else if (ballHidden()) bringBallIn();
                    else if (!cardOpen() && listening) showListeningCard(systemSource);
                    else if (!cardOpen() && hasResult) showLastResult();
                    else openModePicker();
                    return true;
                case MotionEvent.ACTION_CANCEL:
                    if (moved) settleEdge();
                    return true;
                default:
                    return false;
            }
        }
    }
}
