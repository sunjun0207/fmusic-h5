package com.sunjun.fmusic;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.RatingCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import android.widget.RemoteViews;
import androidx.core.app.NotificationCompat;
import androidx.media.app.NotificationCompat.DecoratedMediaCustomViewStyle;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;

/** 后台播放。下拉卡片左侧是歌词，右侧是收藏，点歌词在卡片上切换歌词。 */
public class PlaybackService extends Service {

    static final String CHANNEL_ID = "fmusic-media";
    static final String EXTRA_COMMAND = "fmusic_command";
    private static final int NOTICE_ID = 4108;
    private static final String ACTION_PREV = "com.sunjun.fmusic.PREV";
    private static final String ACTION_TOGGLE = "com.sunjun.fmusic.TOGGLE";
    private static final String ACTION_NEXT = "com.sunjun.fmusic.NEXT";
    private static final String ACTION_CLOSE = "com.sunjun.fmusic.CLOSE";
    private static final String ACTION_LYRIC = "com.sunjun.fmusic.LYRIC";
    private static final String ACTION_FAVORITE = "com.sunjun.fmusic.FAVORITE";

    interface Sink {
        void onAudio(String type, double position, double duration, String extra);
    }

    static final class Track {
        final String url;
        final String title;
        final String artist;
        final String cover;
        final String id;
        final long fetchedAt;

        Track(String url, String title, String artist, String cover, String id, long fetchedAt) {
            this.url = url == null ? "" : url;
            this.title = title == null ? "" : title;
            this.artist = artist == null ? "" : artist;
            this.cover = cover == null ? "" : cover;
            String clean = id == null ? "" : id.trim();
            if (clean.regionMatches(true, 0, "MUSIC_", 0, 6)) clean = clean.substring(6);
            this.id = clean;
            this.fetchedAt = fetchedAt > 0 ? fetchedAt : System.currentTimeMillis();
        }
    }

    private static final long URL_TTL = 12L * 60L * 1000L;

    private static PlaybackService instance;
    private static Sink sink;
    private static String pendingPlay = "";
    private static String pendingTitle = "";
    private static String pendingArtist = "";
    private static String pendingCover = "";
    private static Track pendingNext;
    private static Track pendingPrev;
    private static boolean pendingFavored;
    private static boolean hasPendingFavored;
    private static String pendingLyrics;
    private static boolean hasPendingLyrics;
    private static String pendingSong = "";
    private static boolean hasPendingSong;

    private static final class Line {
        final double time;
        final String text;

        Line(double time, String text) {
            this.time = time;
            this.text = text;
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private MediaPlayer player;
    private MediaSessionCompat session;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private volatile String currentUrl = "";
    private Track nextTrack;
    private Track prevTrack;
    private final ArrayList<Track> cycle = new ArrayList<>();
    private int cycleIndex;
    private boolean cycleLoop;
    private boolean repeatOne;
    private int errorSkips;
    private int handoffs;
    private int continueTries;
    private long handoffAt;
    private long reprimeAt;
    private long refreshAt;
    private int refreshGen;
    private boolean refreshPlaying;
    private String bitrate = "320kmp3";
    private long ignoreFocusLossUntil;
    private long currentFetchedAt;
    private String title = "碎冰音乐";
    private String artist = "正在播放";
    private String coverUrl = "";
    private Bitmap largeIcon;
    private int coverToken;
    private boolean completed;
    private boolean prepared;
    private boolean foreground;
    private boolean playingAudio;
    private boolean closing;
    private boolean allowResume;
    private boolean userPaused;
    private boolean wantPlaying;
    private boolean holdingVideo;
    private boolean inResume;
    private boolean pausedByFocus;
    private boolean recognizeHold;
    private boolean hasFocus;
    private boolean requestingFocus;
    private PowerManager.WakeLock wakeLock;
    private long ignorePauseUntil;
    private boolean favored;
    private boolean lyricOn;
    private boolean lyricLoaded;
    private boolean lyricFetching;
    private int lyricToken;
    private int lyricIndex = -1;
    private String songId = "";
    private String playingId = "";
    private double heldAt;
    private double resumeAt;
    private boolean explicitStop;
    private boolean restored;
    private int snapshotTicks;
    private final ArrayList<Line> lyricLines = new ArrayList<>();
    private String lastControl = "";
    private long lastControlAt;
    private final AudioManager.OnAudioFocusChangeListener focusListener = this::onFocus;

    static void setSink(Sink next) {
        sink = next;
    }

    static PlaybackService get() {
        return instance;
    }

    /** 识曲录音会抢走播放焦点，听的这几秒先别因此把歌停掉。 */
    static void holdForRecognize() {
        PlaybackService service = instance;
        if (service == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            service.handler.post(PlaybackService::holdForRecognize);
            return;
        }
        service.recognizeHold = true;
        long until = SystemClock.elapsedRealtime() + 15000L;
        if (until > service.ignoreFocusLossUntil) service.ignoreFocusLossUntil = until;
    }

    /** 听完后把音频模式和播放按钮恢复，避免暂停/继续点了没反应。 */
    static void releaseRecognizeHold() {
        PlaybackService service = instance;
        if (service == null) return;
        if (Looper.myLooper() != Looper.getMainLooper()) {
            service.handler.post(PlaybackService::releaseRecognizeHold);
            return;
        }
        service.recoverAfterRecognize();
    }

    static void rememberMeta(String title, String artist, String cover) {
        pendingTitle = title == null ? "" : title;
        pendingArtist = artist == null ? "" : artist;
        pendingCover = cover == null ? "" : cover;
    }

    static void rememberFavored(boolean on) {
        pendingFavored = on;
        hasPendingFavored = true;
        PlaybackService service = instance;
        if (service != null) service.setFavorited(on);
    }

    static void rememberLyrics(String payload) {
        pendingLyrics = payload == null ? "" : payload;
        hasPendingLyrics = true;
        PlaybackService service = instance;
        if (service != null) service.setLyrics(pendingLyrics);
    }

    static void rememberSong(String id) {
        pendingSong = id == null ? "" : id.trim();
        hasPendingSong = true;
        PlaybackService service = instance;
        if (service != null) service.setSong(pendingSong);
    }

    static void enqueuePlay(Context context, String url, String songTitle, String songArtist, String cover) {
        PlaybackService service = instance;
        if (service != null) {
            service.setMeta(songTitle, songArtist, cover);
            service.play(url);
            return;
        }
        pendingPlay = url == null ? "" : url;
        rememberMeta(songTitle, songArtist, cover);
        Intent intent = new Intent(context, PlaybackService.class);
        if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent);
        else context.startService(intent);
    }

    static void enqueueNext(String url, String songTitle, String songArtist, String cover) {
        Track track = trackOf(url, songTitle, songArtist, cover);
        PlaybackService service = instance;
        if (service != null) service.nextTrack = track;
        else pendingNext = track;
    }

    static void enqueuePrev(String url, String songTitle, String songArtist, String cover) {
        Track track = trackOf(url, songTitle, songArtist, cover);
        PlaybackService service = instance;
        if (service != null) service.prevTrack = track;
        else pendingPrev = track;
    }

    private static Track trackOf(String url, String songTitle, String songArtist, String cover) {
        return trackOf(url, songTitle, songArtist, cover, "", System.currentTimeMillis());
    }

    private static Track trackOf(String url, String songTitle, String songArtist, String cover, long fetchedAt) {
        return trackOf(url, songTitle, songArtist, cover, "", fetchedAt);
    }

    private static Track trackOf(String url, String songTitle, String songArtist, String cover, String id, long fetchedAt) {
        if (!allowed(url)) return null;
        return new Track(url, songTitle, songArtist, cover, id, fetchedAt);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        handler.post(keepAlive);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        createChannel();
        session = new MediaSessionCompat(this, "fmusic");
        session.setFlags(MediaSessionCompat.FLAG_HANDLES_MEDIA_BUTTONS | MediaSessionCompat.FLAG_HANDLES_TRANSPORT_CONTROLS);
        session.setRatingType(RatingCompat.RATING_HEART);
        session.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() {
                if (acceptControl("toggle")) toggle();
            }

            @Override
            public void onPause() {
                long now = SystemClock.elapsedRealtime();
                if (pausedByFocus || now < transitionUntil || now < ignorePauseUntil) return;
                if (acceptControl("toggle")) pause();
            }

            @Override
            public void onSkipToNext() {
                if (acceptControl("next")) skip(true);
            }

            @Override
            public void onSkipToPrevious() {
                if (acceptControl("prev")) skip(false);
            }

            @Override
            public void onStop() {
                if (acceptControl("close")) closeFromNotification();
            }

            @Override
            public void onSeekTo(long pos) {
                seek(pos / 1000d);
            }

            @Override
            public void onSetRating(RatingCompat rating) {
                if (rating == null) return;
                boolean on = rating.getRatingStyle() == RatingCompat.RATING_HEART && rating.hasHeart();
                if (on == favored || !acceptControl("favorite")) return;
                favored = on;
                hasPendingFavored = false;
                pendingFavored = on;
                showForeground();
                emit("command", 0, 0, on ? "favorite:1" : "favorite:0");
            }

            @Override
            public void onCustomAction(String action, Bundle extras) {
                handleAction(action);
            }
        }, handler);
        session.setPlaybackToLocal(AudioManager.STREAM_MUSIC);
        session.setActive(true);
        if (hasPendingFavored) {
            favored = pendingFavored;
            hasPendingFavored = false;
        }
        if (hasPendingLyrics) {
            applyLyrics(pendingLyrics);
            hasPendingLyrics = false;
            pendingLyrics = null;
        }
        if (hasPendingSong) {
            String id = pendingSong;
            hasPendingSong = false;
            setSong(id);
        }
        if (!pendingTitle.isEmpty() || !pendingArtist.isEmpty() || !pendingCover.isEmpty()) {
            setMeta(pendingTitle, pendingArtist, pendingCover);
            pendingTitle = "";
            pendingArtist = "";
            pendingCover = "";
        }
        showForeground();
        if (!pendingPlay.isEmpty()) {
            String url = pendingPlay;
            pendingPlay = "";
            restored = true;
            play(url);
        } else if (!restored) {
            restored = true;
            restoreSnapshot();
        }
        if (pendingNext != null) {
            nextTrack = pendingNext;
            pendingNext = null;
        }
        if (pendingPrev != null) {
            prevTrack = pendingPrev;
            pendingPrev = null;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent == null ? null : intent.getAction();
        if (action != null && handleAction(action)) return START_STICKY;
        if (player == null && currentUrl.isEmpty() && !restored) {
            restored = true;
            restoreSnapshot();
        }
        if (!foreground) showForeground();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        writeSnapshot();
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(keepAlive);
        handler.removeCallbacks(continuePlay);
        if (!explicitStop) writeSnapshot();
        dropWake();
        stopPlayback();
        if (session != null) {
            session.setActive(false);
            session.release();
            session = null;
        }
        if (instance == this) instance = null;
        super.onDestroy();
    }

    void play(String url) {
        holdingVideo = false;
        wantPlaying = true;
        pausedByFocus = false;
        continueTries = 0;
        holdWake();
        handler.removeCallbacks(continuePlay);
        if (session != null) session.setActive(true);
        if (!allowed(url)) {
            emit("error", 0, 0, "播放地址无效");
            return;
        }
        boolean sameSong = !playingId.isEmpty() && playingId.equals(songId);
        if (sameSong && player != null && !completed && (url.equals(currentUrl) || currentUrlFresh())) {
            if (!safePlaying()) resume();
            else emit("playing", position(), duration(), "");
            return;
        }
        double keep = 0;
        if (sameSong) {
            double now = position();
            keep = now > 1 ? now : heldAt;
        } else {
            nextTrack = null;
            prevTrack = null;
            cycle.clear();
            cycleIndex = 0;
            cycleLoop = false;
            heldAt = 0;
        }
        errorSkips = 0;
        handoffs = 0;
        completed = false;
        userPaused = false;
        allowResume = true;
        if (session != null) session.setActive(true);
        currentUrl = url;
        currentFetchedAt = System.currentTimeMillis();
        resumeAt = keep;
        open(url);
    }

    void setSong(String id) {
        if (id == null) id = "";
        id = id.trim();
        if (id.startsWith("MUSIC_")) id = id.substring(6);
        hasPendingSong = false;
        pendingSong = id;
        if (id.equals(songId)) {
            if (!lyricLoaded && !lyricFetching && !id.isEmpty()) beginLyricFetch();
            return;
        }
        songId = id;
        dropLyrics(false);
        if (lyricOn && (foreground || player != null)) showForeground();
        if (!id.isEmpty()) beginLyricFetch();
    }

    void setLyrics(String payload) {
        hasPendingLyrics = false;
        pendingLyrics = null;
        if ((payload == null || payload.trim().isEmpty()) && !lyricLines.isEmpty()) {
            lyricLoaded = true;
            if (lyricOn) {
                lyricIndex = lyricIndexAt(position());
                if (foreground || player != null) showForeground();
            }
            return;
        }
        applyLyrics(payload);
        if (lyricOn) {
            lyricIndex = lyricIndexAt(position());
            if (foreground || player != null) showForeground();
        }
    }

    private void dropLyrics(boolean clearSong) {
        lyricToken++;
        lyricFetching = false;
        if (clearSong) songId = "";
        lyricLines.clear();
        lyricIndex = -1;
        lyricLoaded = false;
    }

    private void beginLyricFetch() {
        if (songId.isEmpty() || lyricFetching) return;
        lyricFetching = true;
        lyricLoaded = false;
        final String requested = songId;
        final int token = lyricToken;
        new Thread(() -> {
            String payload = downloadLyric(requested);
            handler.post(() -> {
                if (token != lyricToken || !requested.equals(songId)) return;
                lyricFetching = false;
                if ((payload == null || payload.isEmpty()) && !lyricLines.isEmpty()) {
                    lyricLoaded = true;
                } else {
                    applyLyrics(payload == null ? "" : payload);
                }
                if (lyricOn) {
                    lyricIndex = lyricIndexAt(position());
                    if (foreground || player != null) showForeground();
                }
            });
        }, "fmusic-lyric").start();
    }

    private String downloadLyric(String id) {
        String encoded = Uri.encode(id);
        String payload = requestLyric("https://www.kuwo.cn/openapi/v1/www/lyric/getlyric?musicId=" + encoded);
        if (payload != null && !payload.isEmpty()) return payload;
        return requestLyric("https://m.kuwo.cn/newh5/singles/songinfoandlrc?musicId=" + encoded);
    }

    private String requestLyric(String address) {
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(address).openConnection();
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(12000);
                connection.setInstanceFollowRedirects(true);
                connection.setUseCaches(false);
                connection.setRequestProperty("Connection", "close");
                connection.setRequestProperty("User-Agent", "Mozilla/5.0");
                connection.setRequestProperty("Referer", "https://www.kuwo.cn/");
                int code = connection.getResponseCode();
                if (code < 200 || code >= 300) return "";
                return lyricPayload(readLimited(connection.getInputStream()));
            } catch (Exception ignored) {
                if (connection != null) connection.disconnect();
                connection = null;
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        return "";
    }

    private String readLimited(InputStream stream) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = stream.read(buffer)) != -1) {
            total += read;
            if (total > 1500000) break;
            out.write(buffer, 0, read);
        }
        stream.close();
        return out.toString(StandardCharsets.UTF_8.name());
    }

    private String lyricPayload(String json) {
        try {
            JSONObject data = new JSONObject(json).optJSONObject("data");
            if (data == null) return "";
            JSONArray list = data.optJSONArray("lrclist");
            if (list == null) list = data.optJSONArray("lrcList");
            if (list == null) return "";
            StringBuilder builder = new StringBuilder();
            for (int i = 0; i < list.length(); i++) {
                JSONObject row = list.optJSONObject(i);
                if (row == null) continue;
                String text = row.optString("lineLyric", "").replace('\t', ' ').replace('\n', ' ').replace('\r', ' ').trim();
                if (text.isEmpty()) continue;
                if (builder.length() > 0) builder.append('\n');
                builder.append(row.optString("time", "0").trim()).append('\t').append(text);
            }
            return builder.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    private void applyLyrics(String payload) {
        lyricLoaded = true;
        lyricLines.clear();
        if (payload == null || payload.isEmpty()) return;
        String[] rows = payload.split("\n");
        for (String row : rows) {
            int tab = row.indexOf('\t');
            if (tab <= 0) continue;
            double time;
            try {
                time = Double.parseDouble(row.substring(0, tab).trim());
            } catch (NumberFormatException error) {
                continue;
            }
            String text = row.substring(tab + 1).trim();
            if (text.isEmpty()) continue;
            lyricLines.add(new Line(time, text));
        }
        Collections.sort(lyricLines, (a, b) -> Double.compare(a.time, b.time));
    }

    void setFavorited(boolean on) {
        hasPendingFavored = false;
        pendingFavored = on;
        if (favored == on) return;
        favored = on;
        if (foreground || player != null) showForeground();
    }

    void setMeta(String nextTitle, String nextArtist, String nextCover) {
        if (nextTitle != null && !nextTitle.isEmpty()) title = nextTitle;
        if (nextArtist != null && !nextArtist.isEmpty()) artist = nextArtist;
        String next = nextCover == null ? "" : nextCover;
        if (!next.equals(coverUrl)) {
            coverUrl = next;
            loadCover(next);
        }
        if (foreground || player != null) showForeground();
    }

    void pause() {
        double now = position();
        if (now > 0.5) heldAt = now;
        userPaused = true;
        pausedByFocus = false;
        wantPlaying = false;
        allowResume = false;
        handler.removeCallbacks(continuePlay);
        pausePlayer();
        dropWake();
        writeSnapshot();
    }

    void yieldForVideo() {
        holdingVideo = true;
        userPaused = true;
        pausedByFocus = false;
        wantPlaying = false;
        allowResume = false;
        handler.removeCallbacks(continuePlay);
        handler.removeCallbacks(tick);
        playingAudio = false;
        if (safePlaying()) {
            try {
                player.pause();
            } catch (IllegalStateException ignored) {}
        }
        abandonFocus();
        dropWake();
        if (session != null) session.setActive(false);
        hideForeground();
    }

    private void pausePlayer() {
        if (player == null && !playingAudio) return;
        handler.removeCallbacks(tick);
        playingAudio = false;
        if (safePlaying()) {
            try {
                player.pause();
            } catch (IllegalStateException ignored) {}
        }
        emit("paused", position(), duration(), "");
        showForeground();
    }

    void seek(double seconds) {
        if (player == null || completed) return;
        int ms = (int) Math.max(0, seconds * 1000);
        try {
            player.seekTo(ms);
        } catch (IllegalStateException ignored) {}
        showForeground();
    }

    void volume(double level) {
        if (player == null) return;
        float value = (float) Math.max(0, Math.min(1, level));
        try {
            player.setVolume(value, value);
        } catch (IllegalStateException ignored) {}
    }

    void stopFromUser() {
        explicitStop = true;
        clearSnapshot();
        stopPlayback();
    }

    void stopPlayback() {
        boolean active = player != null || foreground || !currentUrl.isEmpty();
        handler.removeCallbacks(tick);
        handler.removeCallbacks(continuePlay);
        currentUrl = "";
        currentFetchedAt = 0;
        nextTrack = null;
        prevTrack = null;
        cycle.clear();
        cycleIndex = 0;
        cycleLoop = false;
        repeatOne = false;
        errorSkips = 0;
        completed = false;
        playingAudio = false;
        wantPlaying = false;
        userPaused = false;
        pausedByFocus = false;
        hasFocus = false;
        allowResume = false;
        releasePlayer();
        abandonFocus();
        dropWake();
        hideForeground();
        publishSession();
        if (active) emit("paused", 0, 0, "");
    }

    private boolean handleAction(String action) {
        if (ACTION_CLOSE.equals(action)) {
            if (acceptControl("close")) closeFromNotification();
            return true;
        }
        if (ACTION_TOGGLE.equals(action)) {
            if (acceptControl("toggle")) toggle();
            return true;
        }
        if (ACTION_NEXT.equals(action)) {
            if (acceptControl("next")) skip(true);
            return true;
        }
        if (ACTION_PREV.equals(action)) {
            if (acceptControl("prev")) skip(false);
            return true;
        }
        if (ACTION_LYRIC.equals(action)) {
            if (acceptControl("lyric")) toggleLyric();
            return true;
        }
        if (ACTION_FAVORITE.equals(action)) {
            if (acceptControl("favorite")) emit("command", 0, 0, "favorite");
            return true;
        }
        return false;
    }

    private void toggleLyric() {
        lyricOn = !lyricOn;
        lyricIndex = lyricOn ? lyricIndexAt(position()) : -1;
        if (lyricOn && lyricLines.isEmpty() && !lyricFetching) beginLyricFetch();
        if (lyricOn) emit("command", 0, 0, "lyric");
        showForeground();
    }

    private int lyricIndexAt(double seconds) {
        int found = -1;
        for (int i = 0; i < lyricLines.size(); i++) {
            if (lyricLines.get(i).time <= seconds + 0.08) found = i;
            else break;
        }
        return found;
    }

    private String lyricText(int index) {
        if (index < 0 || index >= lyricLines.size()) return "";
        return lyricLines.get(index).text;
    }

    private String currentLyricLine() {
        int index = lyricIndexAt(position());
        String line = lyricText(index);
        if (!line.isEmpty()) {
            String next = lyricText(index + 1);
            return next.isEmpty() ? line : line + "\n" + next;
        }
        if (!lyricLoaded) return "歌词加载中";
        return "暂无歌词";
    }

    private String songCredit() {
        if (title.isEmpty()) return artist;
        if (artist.isEmpty()) return title;
        return title + " · " + artist;
    }

    private void closeFromNotification() {
        if (closing) return;
        closing = true;
        explicitStop = true;
        clearSnapshot();
        stopPlayback();
        emit("command", 0, 0, "close");
        stopSelf();
    }

    private boolean acceptControl(String name) {
        long now = SystemClock.elapsedRealtime();
        if (name.equals(lastControl) && now - lastControlAt < 350) return false;
        lastControl = name;
        lastControlAt = now;
        return true;
    }

    private void toggle() {
        if (safePlaying()) {
            pause();
            return;
        }
        userPaused = false;
        pausedByFocus = false;
        wantPlaying = true;
        allowResume = true;
        if (player != null && prepared && !completed && currentUrlFresh()) {
            resume();
            return;
        }
        holdWake();
        if (completed && !repeatOne) {
            Track track = peekUpcoming();
            if (track != null && fresh(track) && allowed(track.url)) {
                takeUpcoming();
                startQueued(track);
                return;
            }
            if (track != null && !track.id.isEmpty()) {
                scheduleRefresh(true);
                return;
            }
            emit("command", 0, 0, "next");
            return;
        }
        if (!songId.isEmpty() || allowed(currentUrl)) {
            resumeCurrent();
            return;
        }
        emit("command", 0, 0, "continue");
    }

    private void resume() {
        if (holdingVideo || player == null || completed || !prepared || inResume) return;
        inResume = true;
        try {
            userPaused = false;
            wantPlaying = true;
            allowResume = true;
            pausedByFocus = false;
            if (session != null) session.setActive(true);
            if (requestFocus() != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                pausedByFocus = true;
                playingAudio = false;
                emit("paused", position(), duration(), "");
                showForeground();
                return;
            }
            pausedByFocus = false;
            holdWake();
            try {
                player.start();
            } catch (IllegalStateException error) {
                return;
            }
            playingAudio = true;
            emit("playing", position(), duration(), "");
            watch();
            showForeground();
        } finally {
            inResume = false;
        }
    }

    String playingUrl() {
        return currentUrl == null ? "" : currentUrl;
    }

    void setRepeatOne(boolean on) {
        repeatOne = on;
    }

    void setUpcoming(String json, boolean loop) {
        ArrayList<Track> next = new ArrayList<>();
        if (json != null && !json.isEmpty()) {
            try {
                JSONArray list = new JSONArray(json);
                for (int i = 0; i < list.length(); i++) {
                    JSONObject row = list.optJSONObject(i);
                    if (row == null) continue;
                    long at = row.optLong("at", System.currentTimeMillis());
                    String br = row.optString("br", "");
                    if (!br.isEmpty()) bitrate = br;
                    Track track = trackOf(row.optString("url", ""), row.optString("title", ""), row.optString("artist", ""), row.optString("cover", ""), row.optString("id", ""), at);
                    if (track == null) continue;
                    if (!next.isEmpty() && track.url.equals(next.get(next.size() - 1).url)) continue;
                    next.add(track);
                }
            } catch (Exception ignored) {}
        }
        refreshGen++;
        int index = 0;
        boolean found = false;
        for (int i = 0; i < next.size(); i++) {
            if (!currentUrl.isEmpty() && currentUrl.equals(next.get(i).url)) {
                found = true;
                index = i + 1;
                break;
            }
        }
        if (found && index >= next.size()) index = loop ? 0 : next.size();
        cycle.clear();
        cycle.addAll(next);
        cycleLoop = loop && !cycle.isEmpty();
        cycleIndex = index;
        nextTrack = peekUpcoming();
    }

    private boolean fresh(Track track) {
        if (track == null) return false;
        if (track.fetchedAt <= 0) return true;
        return System.currentTimeMillis() - track.fetchedAt < URL_TTL;
    }

    private boolean aging(Track track) {
        if (track == null || track.fetchedAt <= 0) return false;
        return System.currentTimeMillis() - track.fetchedAt >= 6L * 60L * 1000L;
    }

    private boolean currentUrlFresh() {
        return currentFetchedAt <= 0 || System.currentTimeMillis() - currentFetchedAt < URL_TTL;
    }

    private void askRefresh() {
        holdWake();
        completed = true;
        prepared = false;
        playingAudio = false;
        handler.removeCallbacks(tick);
        emit("command", 0, 0, "refresh:" + currentUrl);
        showForeground();
    }

    private Track peekUpcoming() {
        if (cycle.isEmpty()) return null;
        int index = cycleIndex;
        if (index >= cycle.size()) {
            if (!cycleLoop) return null;
            index = 0;
        }
        return cycle.get(index);
    }

    private Track takeUpcoming() {
        Track track = peekUpcoming();
        if (track == null) return null;
        cycleIndex += 1;
        if (cycleIndex >= cycle.size() && cycleLoop) cycleIndex = 0;
        nextTrack = peekUpcoming();
        return track;
    }

    private void replayCurrent() {
        if (currentUrl.isEmpty()) {
            emit("ended", position(), duration(), "");
            showForeground();
            return;
        }
        if (player == null) {
            if (!currentUrlFresh()) {
                askRefresh();
                return;
            }
            open(currentUrl);
            return;
        }
        try {
            player.seekTo(0);
            player.start();
        } catch (IllegalStateException error) {
            if (!currentUrlFresh()) {
                askRefresh();
                return;
            }
            open(currentUrl);
            return;
        }
        if (!currentUrlFresh()) emit("command", 0, 0, "reprime");
        completed = false;
        playingAudio = true;
        emit("playing", 0, duration(), "");
        watch();
        showForeground();
    }

    private boolean playUpcoming() {
        if (repeatOne) {
            replayCurrent();
            return true;
        }
        Track track = peekUpcoming();
        if (track == null || !allowed(track.url)) return false;
        takeUpcoming();
        startQueued(track);
        return true;
    }

    private boolean handoffNext() {
        if (repeatOne || holdingVideo) return false;
        long now = SystemClock.elapsedRealtime();
        if (now - handoffAt > 30000) handoffs = 0;
        if (handoffs >= 2) return false;
        handoffs += 1;
        handoffAt = now;
        completed = true;
        prepared = false;
        playingAudio = false;
        handler.removeCallbacks(tick);
        emit("paused", position(), duration(), "");
        emit("command", 0, 0, "next");
        showForeground();
        return true;
    }

    private void maybeReprime() {
        Track next = peekUpcoming();
        boolean due = repeatOne ? !currentUrlFresh() : next == null || aging(next) || !fresh(next);
        if (!due && currentUrlFresh()) return;
        scheduleRefresh(false);
        long now = SystemClock.elapsedRealtime();
        if (now - reprimeAt < 45000) return;
        reprimeAt = now;
        emit("command", 0, 0, "reprime");
    }

    private void scheduleRefresh(boolean playWhenDone) {
        if (holdingVideo) return;
        if (userPaused && !playWhenDone) return;
        if (playWhenDone) {
            userPaused = false;
            wantPlaying = true;
        }
        long now = SystemClock.elapsedRealtime();
        if (!playWhenDone && (refreshPlaying || now - refreshAt < 20000)) return;
        ArrayList<Track> batch = new ArrayList<>();
        if (repeatOne) {
            if (!songId.isEmpty() && (playWhenDone || !currentUrlFresh())) {
                Track current = trackOf(currentUrl.isEmpty() ? "https://kuwo.cn/" : currentUrl, title, artist, coverUrl, songId, currentFetchedAt);
                if (current == null) current = new Track("https://www.kuwo.cn/", title, artist, coverUrl, songId, currentFetchedAt);
                batch.add(current);
            }
        } else {
            for (int n = 0; n < cycle.size() && batch.size() < 4; n++) {
                int index = cycleIndex + n;
                if (index >= cycle.size()) {
                    if (!cycleLoop) break;
                    index = index % cycle.size();
                }
                Track track = cycle.get(index);
                if (track.id.isEmpty()) continue;
                if (!playWhenDone && fresh(track) && !aging(track)) continue;
                batch.add(track);
            }
        }
        if (batch.isEmpty()) {
            if (playWhenDone) scheduleContinue();
            return;
        }
        if (playWhenDone) refreshPlaying = true;
        refreshAt = now;
        final int gen = ++refreshGen;
        final String rate = bitrate;
        final boolean play = playWhenDone;
        final ArrayList<Track> pending = batch;
        holdWake();
        new Thread(() -> {
            ArrayList<Track> done = new ArrayList<>();
            for (Track track : pending) {
                String url = fetchPlayUrl(track.id, rate);
                if (url.isEmpty()) continue;
                Track freshTrack = trackOf(url, track.title, track.artist, track.cover, track.id, System.currentTimeMillis());
                if (freshTrack != null) done.add(freshTrack);
            }
            handler.post(() -> applyFresh(gen, done, play));
        }, "fmusic-url").start();
    }

    private void applyFresh(int gen, ArrayList<Track> done, boolean play) {
        if (gen != refreshGen) return;
        if (play) refreshPlaying = false;
        for (Track freshTrack : done) {
            for (int i = 0; i < cycle.size(); i++) {
                if (freshTrack.id.equals(cycle.get(i).id)) cycle.set(i, freshTrack);
            }
            if (!safePlaying() && freshTrack.id.equals(songId)) {
                currentUrl = freshTrack.url;
                currentFetchedAt = freshTrack.fetchedAt;
            }
        }
        nextTrack = peekUpcoming();
        if (!play || !wantPlaying || userPaused || holdingVideo || safePlaying()) return;
        if (repeatOne) {
            for (Track freshTrack : done) {
                if (!freshTrack.id.equals(songId)) continue;
                currentUrl = freshTrack.url;
                currentFetchedAt = freshTrack.fetchedAt;
                completed = false;
                open(freshTrack.url);
                return;
            }
        }
        Track next = peekUpcoming();
        if (next != null && fresh(next) && playUpcoming()) return;
        scheduleContinue();
    }

    private String fetchPlayUrl(String rid, String br) {
        if (rid == null || rid.isEmpty()) return "";
        String rate = br == null || br.isEmpty() ? bitrate : br;
        boolean flac = rate.toLowerCase(Locale.ROOT).contains("flac");
        String format = flac ? "flac|mp3" : "mp3";
        String plain = "user=0&corp=kuwo&source=kwplayer_ar_5.1.0.0_B_jiakong_vh.apk&p2p=1&type=convert_url2&sig=0&format="
            + format
            + "&rid="
            + rid;
        if (!flac && !rate.isEmpty()) plain += "&br=" + rate;
        String address;
        try {
            address = "https://nmobi.kuwo.cn/mobi.s?f=kuwo&q=" + URLEncoder.encode(KuwoDes.encryptQuery(plain), "UTF-8");
        } catch (Exception error) {
            return "";
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            HttpURLConnection connection = null;
            try {
                connection = (HttpURLConnection) new URL(address).openConnection();
                connection.setConnectTimeout(8000);
                connection.setReadTimeout(12000);
                connection.setInstanceFollowRedirects(true);
                connection.setUseCaches(false);
                connection.setRequestProperty("Connection", "close");
                connection.setRequestProperty("User-Agent", "okhttp/3.10.0");
                int code = connection.getResponseCode();
                if (code < 200 || code >= 300) continue;
                String url = "";
                for (String line : readLimited(connection.getInputStream()).split("\n")) {
                    int eq = line.indexOf('=');
                    if (eq <= 0) continue;
                    if ("url".equals(line.substring(0, eq).trim())) {
                        url = httpsKuwo(line.substring(eq + 1).trim());
                        break;
                    }
                }
                if (allowed(url)) return url;
            } catch (Exception ignored) {
            } finally {
                if (connection != null) connection.disconnect();
            }
        }
        return "";
    }

    private static String httpsKuwo(String url) {
        if (url == null) return "";
        if (!url.regionMatches(true, 0, "http://", 0, 7)) return url;
        Uri uri = Uri.parse(url);
        String host = uri.getHost();
        if (host == null) return url;
        host = host.toLowerCase(Locale.ROOT);
        if (!"kuwo.cn".equals(host) && !host.endsWith(".kuwo.cn")) return url;
        return "https://" + url.substring(7);
    }

    private long transitionUntil;

    private void armTransition() {
        long until = SystemClock.elapsedRealtime() + 3000;
        transitionUntil = until;
        ignorePauseUntil = until;
        ignoreFocusLossUntil = SystemClock.elapsedRealtime() + 2000;
    }

    private void scheduleContinue() {
        if (repeatOne || holdingVideo || userPaused || pausedByFocus) return;
        handler.removeCallbacks(continuePlay);
        handler.post(continuePlay);
    }

    private final Runnable continuePlay = new Runnable() {
        @Override
        public void run() {
            if (holdingVideo || userPaused || pausedByFocus || safePlaying()) {
                continueTries = 0;
                return;
            }
            holdWake();
            if (player != null && prepared && !completed && currentUrlFresh() && hasFocus) {
                resume();
                if (safePlaying()) {
                    continueTries = 0;
                    return;
                }
            }
            Track next = peekUpcoming();
            if (next != null && fresh(next) && playUpcoming()) {
                continueTries = 0;
                return;
            }
            if (continueTries >= 6) {
                continueTries = 0;
                wantPlaying = true;
                playingAudio = false;
                showForeground();
                if (!safePlaying()) dropWake();
                return;
            }
            continueTries += 1;
            wantPlaying = true;
            completed = true;
            playingAudio = false;
            emit("paused", position(), duration(), "");
            // 只向前要一次新地址，后面只刷新当前这首，避免后台连续跳歌。
            emit("command", 0, 0, continueTries == 1 ? "next" : "continue");
            showForeground();
            handler.postDelayed(this, 4000);
        }
    };

    private final Runnable keepAlive = new Runnable() {
        @Override
        public void run() {
            handler.postDelayed(this, 3000);
            if (wantPlaying && !userPaused && !holdingVideo) FMusicAudio.wake();
            if (pausedByFocus || !hasFocus || holdingVideo || userPaused || !wantPlaying || completed || safePlaying()) return;
            if (player == null || !prepared || !currentUrlFresh()) return;
            resume();
        }
    };

    private void skip(boolean toNext) {
        userPaused = false;
        pausedByFocus = false;
        wantPlaying = true;
        allowResume = true;
        if (toNext) {
            if (repeatOne) {
                replayCurrent();
                return;
            }
            Track track = peekUpcoming();
            if (track == null || !allowed(track.url)) {
                if (track != null && !track.id.isEmpty()) {
                    scheduleRefresh(true);
                    return;
                }
                holdWake();
                emit("command", 0, 0, "next");
                return;
            }
            if (!fresh(track)) {
                holdWake();
                scheduleRefresh(true);
                return;
            }
            takeUpcoming();
            startQueued(track);
            return;
        }
        Track track = prevTrack;
        if (track != null && !track.id.isEmpty() && (!fresh(track) || !allowed(track.url))) {
            playFetched(track);
            return;
        }
        if (track == null || !fresh(track) || !allowed(track.url) || track.url.equals(currentUrl)) {
            holdWake();
            emit("command", 0, 0, "prev");
            return;
        }
        startQueued(track);
    }

    private void startQueued(Track track) {
        prevTrack = null;
        dropLyrics(true);
        if (track.title != null && !track.title.isEmpty()) title = track.title;
        if (track.artist != null && !track.artist.isEmpty()) artist = track.artist;
        if (track.cover != null && !track.cover.equals(coverUrl)) {
            coverUrl = track.cover;
            loadCover(track.cover);
        }
        completed = false;
        holdingVideo = false;
        userPaused = false;
        pausedByFocus = false;
        wantPlaying = true;
        allowResume = true;
        holdWake();
        if (session != null) session.setActive(true);
        currentUrl = track.url;
        currentFetchedAt = track.fetchedAt;
        if (!track.id.isEmpty()) setSong(track.id);
        else dropLyrics(true);
        resumeAt = 0;
        heldAt = 0;
        open(track.url);
        emit("advanced", 0, 0, track.url + "\n" + track.id);
    }

    private void open(String url) {
        playingId = songId;
        releasePlayer();
        prepared = false;
        requestFocus();
        showForeground();
        MediaPlayer next = new MediaPlayer();
        player = next;
        AudioAttributes.Builder playbackAudio = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC);
        if (Build.VERSION.SDK_INT >= 29) playbackAudio.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL);
        next.setAudioAttributes(playbackAudio.build());
        next.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
        armTransition();
        next.setOnPreparedListener(ready -> {
            if (player != next) return;
            prepared = true;
            errorSkips = 0;
            handoffs = 0;
            continueTries = 0;
            wantPlaying = true;
            armTransition();
            double startedAt = 0;
            if (resumeAt > 1) {
                startedAt = resumeAt;
                try {
                    ready.seekTo((int) (resumeAt * 1000));
                } catch (IllegalStateException ignored) {}
                resumeAt = 0;
            }
            if (holdingVideo || userPaused) {
                emit("paused", startedAt, 0, "");
                return;
            }
            if (requestFocus() != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                pausedByFocus = true;
                playingAudio = false;
                completed = false;
                emit("paused", 0, 0, "");
                showForeground();
                return;
            }
            pausedByFocus = false;
            holdWake();
            ready.start();
            completed = false;
            playingAudio = true;
            double at = position();
            if (at < 0.5 && startedAt > 0) at = startedAt;
            if (at > 0.5) heldAt = at;
            emit("playing", at, duration(), "");
            watch();
            showForeground();
        });
        next.setOnCompletionListener(done -> {
            if (player != next) return;
            completed = true;
            playingAudio = false;
            handler.removeCallbacks(tick);
            Track nextTrack = peekUpcoming();
            if (repeatOne || (nextTrack != null && fresh(nextTrack))) {
                if (playUpcoming()) return;
            }
            continueTries = 0;
            if ((repeatOne && !songId.isEmpty()) || (nextTrack != null && !nextTrack.id.isEmpty())) {
                scheduleRefresh(true);
                return;
            }
            scheduleContinue();
        });
        next.setOnErrorListener((mp, what, extra) -> {
            if (player != next) return true;
            // 切歌重新申请音频焦点时，未准备好的播放器会被误启动，系统回报 -38，随后仍会正常开播。
            if (!prepared && (what == -38 || extra == -38)) return true;
            if (repeatOne) {
                if (errorSkips < 1) {
                    errorSkips += 1;
                    askRefresh();
                    return true;
                }
            } else {
                completed = true;
                playingAudio = false;
                handler.removeCallbacks(tick);
                Track upcoming = peekUpcoming();
                if ((upcoming != null && !upcoming.id.isEmpty()) || !songId.isEmpty()) {
                    scheduleRefresh(true);
                    return true;
                }
                scheduleContinue();
                return true;
            }
            errorSkips = 0;
            completed = true;
            prepared = false;
            playingAudio = false;
            handler.removeCallbacks(tick);
            emit("error", 0, 0, "播放失败");
            showForeground();
            return true;
        });
        try {
            Map<String, String> headers = new HashMap<>();
            headers.put("User-Agent", "Mozilla/5.0");
            headers.put("Referer", "https://www.kuwo.cn/");
            next.setDataSource(this, Uri.parse(url), headers);
            next.prepareAsync();
        } catch (Exception error) {
            playingAudio = false;
            emit("error", 0, 0, "播放失败");
            showForeground();
        }
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (player == null || completed || !safePlaying()) return;
            double now = position();
            if (now > 0.5) heldAt = now;
            snapshotTicks += 1;
            if (snapshotTicks >= 10) {
                snapshotTicks = 0;
                writeSnapshot();
            }
            emit("time", now > 0 ? now : heldAt, duration(), "");
            maybeReprime();
            if (lyricOn) {
                int next = lyricIndexAt(position());
                if (next != lyricIndex) {
                    lyricIndex = next;
                    showForeground();
                }
            }
            handler.postDelayed(this, 500);
        }
    };

    private void watch() {
        handler.removeCallbacks(tick);
        handler.post(tick);
    }

    private boolean safePlaying() {
        try {
            return player != null && player.isPlaying();
        } catch (IllegalStateException error) {
            return false;
        }
    }

    private double position() {
        try {
            return player == null ? 0 : player.getCurrentPosition() / 1000d;
        } catch (IllegalStateException error) {
            return 0;
        }
    }

    private double duration() {
        try {
            int ms = player == null ? 0 : player.getDuration();
            return ms > 0 ? ms / 1000d : 0;
        } catch (IllegalStateException error) {
            return 0;
        }
    }

    private void releasePlayer() {
        if (player == null) return;
        MediaPlayer old = player;
        player = null;
        prepared = false;
        try {
            old.setOnErrorListener(null);
            old.setOnPreparedListener(null);
            old.setOnCompletionListener(null);
            old.reset();
            old.release();
        } catch (Exception ignored) {}
    }

    private int requestFocus() {
        if (audioManager == null) return AudioManager.AUDIOFOCUS_REQUEST_FAILED;
        requestingFocus = true;
        try {
            int result;
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusRequest == null) {
                    AudioFocusRequest.Builder builder = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(
                            new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                                .build()
                        )
                        .setOnAudioFocusChangeListener(focusListener, handler)
                        .setWillPauseWhenDucked(false)
                        .setAcceptsDelayedFocusGain(true);
                    focusRequest = builder.build();
                }
                result = audioManager.requestAudioFocus(focusRequest);
            } else {
                result = audioManager.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN);
            }
            hasFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED;
            if (hasFocus) ignoreFocusLossUntil = Math.max(ignoreFocusLossUntil, SystemClock.elapsedRealtime() + 1200);
            return result;
        } finally {
            requestingFocus = false;
        }
    }

    private void abandonFocus() {
        if (audioManager == null) return;
        hasFocus = false;
        if (Build.VERSION.SDK_INT >= 26 && focusRequest != null) audioManager.abandonAudioFocusRequest(focusRequest);
        else audioManager.abandonAudioFocus(focusListener);
    }

    private void onFocus(int change) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            handler.post(() -> onFocus(change));
            return;
        }
        if (holdingVideo || requestingFocus || recognizeHold) return;
        if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) return;
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (SystemClock.elapsedRealtime() < ignoreFocusLossUntil) return;
            if (userPaused || player == null) return;
            if (!safePlaying() && !playingAudio) return;
            hasFocus = false;
            pausedByFocus = true;
            allowResume = true;
            pausePlayer();
            return;
        }
        if (change == AudioManager.AUDIOFOCUS_GAIN) {
            hasFocus = true;
            if (pausedByFocus && !userPaused && !holdingVideo && player != null && !completed && !safePlaying()) {
                pausedByFocus = false;
                resume();
            }
        }
    }

    private void recoverAfterRecognize() {
        recognizeHold = false;
        if (audioManager != null) {
            try {
                audioManager.setMode(AudioManager.MODE_NORMAL);
            } catch (Exception ignored) {}
        }
        if (holdingVideo || player == null) {
            showForeground();
            return;
        }
        if (userPaused || !wantPlaying) {
            pausedByFocus = false;
            if (safePlaying()) pausePlayer();
            else showForeground();
            return;
        }
        pausedByFocus = false;
        requestFocus();
        if (!prepared || completed) {
            showForeground();
            return;
        }
        if (!safePlaying()) {
            try {
                if (session != null) session.setActive(true);
                player.start();
            } catch (IllegalStateException error) {
                playingAudio = false;
                emit("paused", position(), duration(), "");
                showForeground();
                return;
            }
        }
        playingAudio = true;
        emit("playing", position(), duration(), "");
        watch();
        showForeground();
    }

    private void holdWake() {
        if (wakeLock == null) {
            PowerManager manager = (PowerManager) getSystemService(POWER_SERVICE);
            if (manager == null) return;
            wakeLock = manager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fmusic:playback");
            wakeLock.setReferenceCounted(false);
        }
        if (!wakeLock.isHeld()) wakeLock.acquire(3L * 60L * 60L * 1000L);
    }

    private void dropWake() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
    }

    private void showForeground() {
        if (holdingVideo) return;
        long guard = SystemClock.elapsedRealtime() + 600;
        if (guard > ignorePauseUntil) ignorePauseUntil = guard;
        publishSession();
        int playIcon = playingAudio ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play;
        String playLabel = playingAudio ? "暂停" : "播放";
        RemoteViews player = playerView();
        Notification notice = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_music)
            .setLargeIcon(largeIcon)
            .setContentTitle(lyricOn ? currentLyricLine().replace('\n', ' ') : title)
            .setContentText(lyricOn ? songCredit() : artist)
            .setContentIntent(openApp())
            .setDeleteIntent(actionIntent(ACTION_CLOSE, 4))
            .setOngoing(playingAudio)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setCategory(NotificationCompat.CATEGORY_TRANSPORT)
            .setColor(0xFFA56A2C)
            .setCustomContentView(player)
            .setCustomBigContentView(player)
            .addAction(new NotificationCompat.Action(android.R.drawable.ic_media_previous, "上一首", actionIntent(ACTION_PREV, 1)))
            .addAction(new NotificationCompat.Action(playIcon, playLabel, actionIntent(ACTION_TOGGLE, 2)))
            .addAction(new NotificationCompat.Action(android.R.drawable.ic_media_next, "下一首", actionIntent(ACTION_NEXT, 3)))
            .setStyle(new DecoratedMediaCustomViewStyle()
                .setMediaSession(session == null ? null : session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2))
            .build();
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTICE_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
        } else {
            startForeground(NOTICE_ID, notice);
        }
        foreground = true;
    }

    private void hideForeground() {
        if (!foreground) return;
        foreground = false;
        stopForeground(true);
    }

    private void publishSession() {
        if (session == null) return;
        int state = playingAudio
            ? PlaybackStateCompat.STATE_PLAYING
            : (currentUrl.isEmpty() ? PlaybackStateCompat.STATE_STOPPED : PlaybackStateCompat.STATE_PAUSED);
        PlaybackStateCompat.CustomAction lyricAction = new PlaybackStateCompat.CustomAction.Builder(
            ACTION_LYRIC,
            lyricOn ? "关闭歌词" : "词",
            lyricOn ? R.drawable.ic_stat_lyric_on : R.drawable.ic_stat_lyric
        ).setExtras(new Bundle()).build();
        PlaybackStateCompat.CustomAction favAction = new PlaybackStateCompat.CustomAction.Builder(
            ACTION_FAVORITE,
            favored ? "取消收藏" : "收藏",
            favored ? R.drawable.ic_stat_heart : R.drawable.ic_stat_heart_outline
        ).setExtras(new Bundle()).build();
        session.setPlaybackState(new PlaybackStateCompat.Builder()
            .setActions(
                PlaybackStateCompat.ACTION_PLAY
                    | PlaybackStateCompat.ACTION_PAUSE
                    | PlaybackStateCompat.ACTION_PLAY_PAUSE
                    | PlaybackStateCompat.ACTION_SKIP_TO_NEXT
                    | PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackStateCompat.ACTION_STOP
                    | PlaybackStateCompat.ACTION_SEEK_TO
                    | PlaybackStateCompat.ACTION_SET_RATING
            )
            .addCustomAction(lyricAction)
            .addCustomAction(favAction)
            .setState(state, (long) (position() * 1000), playingAudio ? 1f : 0f)
            .build());
        String shownTitle = lyricOn ? currentLyricLine().replace('\n', ' ') : title;
        String shownText = lyricOn ? songCredit() : artist;
        MediaMetadataCompat.Builder meta = new MediaMetadataCompat.Builder()
            .putString(MediaMetadataCompat.METADATA_KEY_TITLE, shownTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, shownText)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_TITLE, shownTitle)
            .putString(MediaMetadataCompat.METADATA_KEY_DISPLAY_SUBTITLE, shownText)
            .putLong(MediaMetadataCompat.METADATA_KEY_DURATION, (long) (duration() * 1000))
            .putRating(MediaMetadataCompat.METADATA_KEY_USER_RATING, RatingCompat.newHeartRating(favored));
        if (largeIcon != null) meta.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, largeIcon);
        session.setMetadata(meta.build());
    }

    private void loadCover(String url) {
        int token = ++coverToken;
        if (url == null || url.isEmpty() || !url.startsWith("https://")) {
            largeIcon = null;
            if (foreground) showForeground();
            return;
        }
        new Thread(() -> {
            Bitmap bitmap = fetchBitmap(url);
            handler.post(() -> {
                if (token != coverToken) return;
                largeIcon = bitmap;
                if (foreground || player != null) showForeground();
            });
        }, "fmusic-cover").start();
    }

    private static Bitmap fetchBitmap(String url) {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(url).openConnection();
            conn.setConnectTimeout(8000);
            conn.setReadTimeout(8000);
            conn.setInstanceFollowRedirects(true);
            conn.setRequestProperty("User-Agent", "Mozilla/5.0");
            if (conn.getResponseCode() >= 400) return null;
            try (InputStream in = conn.getInputStream()) {
                Bitmap raw = BitmapFactory.decodeStream(in);
                if (raw == null) return null;
                int max = 256;
                int width = raw.getWidth();
                int height = raw.getHeight();
                if (width <= max && height <= max) return raw;
                float scale = Math.min(max / (float) width, max / (float) height);
                return Bitmap.createScaledBitmap(raw, Math.max(1, Math.round(width * scale)), Math.max(1, Math.round(height * scale)), true);
            }
        } catch (Exception error) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private RemoteViews playerView() {
        RemoteViews views = new RemoteViews(getPackageName(), R.layout.notification_player);
        boolean night = (getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
        int ink = night ? 0xFFFFFFFF : 0xFF1A1A1A;
        int mute = night ? 0xFFB8C4C2 : 0xFF5C6B68;
        if (lyricOn) {
            views.setTextViewText(R.id.notif_title, currentLyricLine());
            views.setTextColor(R.id.notif_title, ink);
            views.setTextViewText(R.id.notif_artist, songCredit());
            views.setTextColor(R.id.notif_artist, mute);
            views.setTextColor(R.id.notif_lyric_btn, 0xFFFFFFFF);
            views.setInt(R.id.notif_lyric_btn, "setBackgroundResource", R.drawable.bg_notif_chip_on);
        } else {
            views.setTextViewText(R.id.notif_title, title);
            views.setTextColor(R.id.notif_title, ink);
            views.setTextViewText(R.id.notif_artist, artist);
            views.setTextColor(R.id.notif_artist, mute);
            views.setTextColor(R.id.notif_lyric_btn, ink);
            views.setInt(R.id.notif_lyric_btn, "setBackgroundResource", R.drawable.bg_notif_chip);
        }
        if (largeIcon != null) views.setImageViewBitmap(R.id.notif_cover, largeIcon);
        else views.setImageViewResource(R.id.notif_cover, R.drawable.ic_stat_music);
        views.setImageViewResource(R.id.notif_fav, favored ? R.drawable.ic_stat_heart : R.drawable.ic_stat_heart_outline);
        views.setInt(R.id.notif_fav, "setColorFilter", favored ? 0xFFE11D48 : ink);
        views.setOnClickPendingIntent(R.id.notif_lyric_btn, actionIntent(ACTION_LYRIC, 8));
        views.setOnClickPendingIntent(R.id.notif_fav, actionIntent(ACTION_FAVORITE, 9));
        return views;
    }

    private PendingIntent openApp() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.setAction(Intent.ACTION_MAIN);
        intent.addCategory(Intent.CATEGORY_LAUNCHER);
        intent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 6, intent, flags);
    }

    private PendingIntent actionIntent(String action, int request) {
        Intent intent = new Intent(this, PlaybackService.class);
        intent.setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, request, intent, flags);
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < 26) return;
        NotificationChannel channel = new NotificationChannel(CHANNEL_ID, "正在播放", NotificationManager.IMPORTANCE_DEFAULT);
        channel.setDescription("歌曲播放和控制");
        channel.setSound(null, null);
        channel.enableVibration(false);
        channel.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager != null) manager.createNotificationChannel(channel);
    }

    private void emit(String type, double position, double duration, String extra) {
        Sink current = sink;
        if (current != null) current.onAudio(type, position, duration, extra == null ? "" : extra);
    }

    String currentSongId() {
        return songId == null ? "" : songId;
    }

    double positionSeconds() {
        double now = position();
        return now > 0.3 ? now : heldAt;
    }

    String playbackState() {
        try {
            JSONObject saved = new JSONObject();
            saved.put("id", songId == null ? "" : songId);
            saved.put("title", title == null ? "" : title);
            saved.put("artist", artist == null ? "" : artist);
            saved.put("cover", coverUrl == null ? "" : coverUrl);
            saved.put("position", positionSeconds());
            saved.put("playing", safePlaying());
            return saved.toString();
        } catch (Exception error) {
            return "";
        }
    }

    private void resumeCurrent() {
        userPaused = false;
        pausedByFocus = false;
        wantPlaying = true;
        allowResume = true;
        double at = heldAt > 0.5 ? heldAt : position();
        if (player != null && prepared && !completed && currentUrlFresh()) {
            resume();
            return;
        }
        resumeAt = at;
        if (!songId.isEmpty()) {
            holdWake();
            final String rid = songId;
            final String rate = bitrate;
            new Thread(() -> {
                String url = fetchPlayUrl(rid, rate);
                handler.post(() -> {
                    if (userPaused || holdingVideo || !rid.equals(songId)) return;
                    if (!allowed(url)) {
                        emit("command", 0, 0, "continue");
                        return;
                    }
                    currentUrl = url;
                    currentFetchedAt = System.currentTimeMillis();
                    completed = false;
                    open(url);
                });
            }, "fmusic-url").start();
            return;
        }
        if (allowed(currentUrl)) {
            completed = false;
            open(currentUrl);
            return;
        }
        emit("command", 0, 0, "continue");
    }

    private void playFetched(Track track) {
        if (track == null || track.id.isEmpty()) {
            emit("command", 0, 0, "continue");
            return;
        }
        holdWake();
        userPaused = false;
        wantPlaying = true;
        final String rate = bitrate;
        new Thread(() -> {
            String url = fetchPlayUrl(track.id, rate);
            Track freshTrack = allowed(url)
                ? trackOf(url, track.title, track.artist, track.cover, track.id, System.currentTimeMillis())
                : null;
            handler.post(() -> {
                if (holdingVideo) return;
                if (freshTrack == null) {
                    emit("command", 0, 0, "continue");
                    return;
                }
                resumeAt = 0;
                heldAt = 0;
                startQueued(freshTrack);
            });
        }, "fmusic-url").start();
    }

    private File snapshotFile() {
        return new File(getFilesDir(), "playback-state.json");
    }

    private void clearSnapshot() {
        File file = snapshotFile();
        if (file.isFile()) file.delete();
    }

    private void writeSnapshot() {
        if (explicitStop) return;
        if ((songId == null || songId.isEmpty()) && (currentUrl == null || currentUrl.isEmpty())) return;
        FileOutputStream out = null;
        try {
            JSONObject saved = new JSONObject();
            saved.put("id", songId == null ? "" : songId);
            saved.put("url", currentUrl == null ? "" : currentUrl);
            saved.put("title", title == null ? "" : title);
            saved.put("artist", artist == null ? "" : artist);
            saved.put("cover", coverUrl == null ? "" : coverUrl);
            saved.put("br", bitrate == null ? "" : bitrate);
            saved.put("fetchedAt", currentFetchedAt);
            double at = position();
            if (at < 0.5) at = heldAt;
            saved.put("position", at);
            saved.put("playing", wantPlaying && !userPaused && !holdingVideo);
            saved.put("paused", userPaused);
            saved.put("repeatOne", repeatOne);
            saved.put("loop", cycleLoop);
            JSONArray queue = new JSONArray();
            for (Track track : cycle) {
                if (track == null || track.id.isEmpty()) continue;
                JSONObject item = new JSONObject();
                item.put("id", track.id);
                item.put("url", track.url);
                item.put("title", track.title);
                item.put("artist", track.artist);
                item.put("cover", track.cover);
                item.put("fetchedAt", track.fetchedAt);
                queue.put(item);
            }
            saved.put("queue", queue);
            out = new FileOutputStream(snapshotFile());
            out.write(saved.toString().getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
        } finally {
            if (out != null) {
                try {
                    out.close();
                } catch (Exception ignored) {}
            }
        }
    }

    private void restoreSnapshot() {
        File file = snapshotFile();
        if (!file.isFile() || file.length() <= 0 || file.length() > 200000) return;
        FileInputStream in = null;
        try {
            byte[] bytes = new byte[(int) file.length()];
            in = new FileInputStream(file);
            int offset = 0;
            while (offset < bytes.length) {
                int n = in.read(bytes, offset, bytes.length - offset);
                if (n < 0) break;
                offset += n;
            }
            if (offset <= 0) return;
            JSONObject saved = new JSONObject(new String(bytes, 0, offset, StandardCharsets.UTF_8));
            songId = saved.optString("id", "");
            playingId = songId;
            currentUrl = saved.optString("url", "");
            title = saved.optString("title", title == null ? "" : title);
            artist = saved.optString("artist", artist == null ? "" : artist);
            String cover = saved.optString("cover", "");
            if (!cover.isEmpty()) {
                coverUrl = cover;
                loadCover(cover);
            }
            String rate = saved.optString("br", "");
            if (!rate.isEmpty()) bitrate = rate;
            currentFetchedAt = saved.optLong("fetchedAt", 0);
            heldAt = saved.optDouble("position", 0);
            repeatOne = saved.optBoolean("repeatOne", false);
            cycleLoop = saved.optBoolean("loop", false);
            cycle.clear();
            JSONArray queue = saved.optJSONArray("queue");
            if (queue != null) {
                for (int i = 0; i < queue.length(); i++) {
                    JSONObject item = queue.optJSONObject(i);
                    if (item == null || item.optString("id").isEmpty()) continue;
                    Track track = trackOf(
                        item.optString("url"),
                        item.optString("title"),
                        item.optString("artist"),
                        item.optString("cover"),
                        item.optString("id"),
                        item.optLong("fetchedAt")
                    );
                    if (track == null) {
                        track = new Track(
                            "https://www.kuwo.cn/",
                            item.optString("title"),
                            item.optString("artist"),
                            item.optString("cover"),
                            item.optString("id"),
                            1
                        );
                    }
                    cycle.add(track);
                }
            }
            boolean playing = saved.optBoolean("playing", false);
            boolean paused = saved.optBoolean("paused", false);
            showForeground();
            if (playing && !paused && (!songId.isEmpty() || allowed(currentUrl))) {
                userPaused = false;
                wantPlaying = true;
                resumeAt = heldAt;
                if (allowed(currentUrl) && currentUrlFresh()) open(currentUrl);
                else if (!songId.isEmpty()) resumeCurrent();
            } else if (!songId.isEmpty() || allowed(currentUrl)) {
                userPaused = true;
                wantPlaying = false;
                showForeground();
            }
        } catch (Exception ignored) {
        } finally {
            if (in != null) {
                try {
                    in.close();
                } catch (Exception ignored) {}
            }
        }
    }

    static boolean allowed(String url) {
        if (url == null || url.isEmpty()) return false;
        Uri uri = Uri.parse(url);
        if (uri == null || !"https".equalsIgnoreCase(uri.getScheme())) return false;
        String host = uri.getHost();
        if (host == null) return false;
        host = host.toLowerCase(Locale.ROOT);
        return "kuwo.cn".equals(host) || host.endsWith(".kuwo.cn");
    }
}
