package com.patrisius.cahaya.ui;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import is.xyz.mpv.MPVLib;

/** v1.46.0: Cahaya's built-in music player — a foreground service
 *  in its own process (":music"), so it owns a private mpv
 *  instance (MPVLib is a process-wide singleton) and keeps playing
 *  even if the main Cahaya process is killed or the display sleeps.
 *
 *  Sleep survival: foreground service + a PARTIAL_WAKE_LOCK and a
 *  WIFI_LOCK held while playing + no auto-pause on audio-becoming-
 *  noisy (the display going off must not stop music). The box
 *  already has Cahaya in the Doze whitelist (dumpsys, 2026-11-12);
 *  MusicActivity also offers the battery-optimisation prompt.
 *
 *  Commands arrive as startService intents (cross-process safe);
 *  state goes out as a broadcast (BROADCAST_STATE). Audio comes
 *  from the same bundled yt-dlp resolver the TV tab uses — the
 *  audio HLS manifest of the YouTube video. The next track is
 *  pre-resolved while the current one plays, so Next is instant. */
public class MusicService extends Service implements MPVLib.EventObserver {
    public static final String ACTION_PLAY_QUEUE =
            "com.patrisius.cahaya.music.PLAY_QUEUE";
    public static final String ACTION_TOGGLE =
            "com.patrisius.cahaya.music.TOGGLE";
    public static final String ACTION_NEXT =
            "com.patrisius.cahaya.music.NEXT";
    public static final String ACTION_PREV =
            "com.patrisius.cahaya.music.PREV";
    public static final String ACTION_STOP =
            "com.patrisius.cahaya.music.STOP";

    public static final String BROADCAST_STATE =
            "com.patrisius.cahaya.music.STATE";
    public static final String EXTRA_STATE = "state";       // playing|paused|loading|stopped|error
    public static final String EXTRA_TITLE = "title";
    public static final String EXTRA_ARTIST = "artist";
    public static final String EXTRA_INDEX = "index";
    public static final String EXTRA_VIDEO_ID = "video_id";

    public static final String EXTRA_QUEUE = "queue";       // ArrayList<MusicTrack>
    public static final String EXTRA_INDEX_START = "index";

    private static final String CHANNEL_ID = "cahaya_music";
    private static final int NOTIF_ID = 1001;

    // mpv event ids (see PlayerActivity): 7 = END_FILE, 8 = FILE_LOADED.
    private static final int EVENT_END_FILE = 7;
    private static final int EVENT_FILE_LOADED = 8;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final java.util.concurrent.ExecutorService worker =
            java.util.concurrent.Executors.newSingleThreadExecutor();

    private java.util.List<MusicTrack> queue = new java.util.ArrayList<>();
    private int currentIndex = -1;
    private boolean playing = false;
    private boolean loading = false;
    private boolean mpvReady = false;
    /** Set before a loadfile so the outgoing file's END_FILE is
     *  ignored (same guard as PlayerActivity's Next switch). */
    private boolean suppressEndFile = false;
    /** Prefetched audio URLs, videoId -> url. */
    private final java.util.Map<String, String> prefetch =
            new java.util.HashMap<>();

    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private boolean hasFocus = false;

    @Override
    public void onCreate() {
        super.onCreate();
        createChannel();
        // Foreground at once — Android kills a service that does
        // not call startForeground within seconds of starting.
        startForegroundCompat(NOTIF_ID, buildNotification("Cahaya Music",
                "Ready", false));
        initMpv();
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Cahaya:music");
        WifiManager wm = (WifiManager) getApplicationContext()
                .getSystemService(Context.WIFI_SERVICE);
        wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "Cahaya:music");
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
    }

    private int foregroundType() {
        if (Build.VERSION.SDK_INT >= 29) {
            return android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
        }
        return 0;
    }

    private void startForegroundCompat(int id, Notification n) {
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(id, n, foregroundType());
        } else {
            startForeground(id, n);
        }
    }

    private void initMpv() {
        try {
            MPVLib.setLogFile(new java.io.File(getFilesDir(), "music-mpv.log"));
            MPVLib.create(this);
            MPVLib.setEventObserver(this);
            // Audio only — no video, no surface, no window.
            MPVLib.setOptionString("vo", "null");
            MPVLib.setOptionString("force-window", "no");
            MPVLib.setOptionString("video", "no");
            MPVLib.setOptionString("ao", "audiotrack,opensles");
            MPVLib.setOptionString("audio-channels", "stereo");
            MPVLib.setOptionString("cache", "yes");
            MPVLib.setOptionString("cache-secs", "30");
            MPVLib.setOptionString("idle", "yes");
            // Same browser UA as the video player (some hosts
            // bot-block mpv's default UA).
            MPVLib.setOptionString("user-agent",
                    "Mozilla/5.0 (Linux; Android 11; B866F) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
            // URLs are already direct streams; mpv's ytdl hook
            // would try to run a yt-dlp binary that does not exist.
            MPVLib.setOptionString("ytdl", "no");
            MPVLib.setOptionString("tls-verify", "no");
            MPVLib.init();
            mpvReady = true;
            TvLog.log("music mpv ready");
        } catch (Throwable t) {
            TvLog.log("music mpv init FAILED: " + t);
            mpvReady = false;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent == null || intent.getAction() == null) return START_STICKY;
        String action = intent.getAction();
        if (ACTION_PLAY_QUEUE.equals(action)) {
            java.util.ArrayList<MusicTrack> q =
                    intent.getParcelableArrayListExtra(EXTRA_QUEUE);
            int idx = intent.getIntExtra(EXTRA_INDEX_START, 0);
            if (q != null && !q.isEmpty()) {
                queue = q;
                prefetch.clear();
                playIndex(Math.max(0, Math.min(idx, q.size() - 1)));
            }
        } else if (ACTION_TOGGLE.equals(action)) {
            toggle();
        } else if (ACTION_NEXT.equals(action)) {
            next();
        } else if (ACTION_PREV.equals(action)) {
            prev();
        } else if (ACTION_STOP.equals(action)) {
            stopPlayback();
        }
        return START_STICKY;
    }

    /** Play queue[index]. Resolves the audio URL on a worker
     *  thread (yt-dlp takes ~15-25 s on the box) and prefetches
     *  the next track while this one plays. */
    private void playIndex(final int index) {
        if (index < 0 || index >= queue.size()) return;
        currentIndex = index;
        final MusicTrack track = queue.get(index);
        loading = true;
        playing = false;
        updateNotification();
        broadcast("loading");
        worker.execute(() -> {
            String url = prefetch.remove(track.videoId);
            if (url == null) {
                IptvPlaylist.Resolved r = YtDlpResolver.resolve(
                        MusicService.this, track.videoId);
                if (r != null) {
                    url = (r.audioUrl != null && !r.audioUrl.isEmpty())
                            ? r.audioUrl : r.videoUrl;
                }
            }
            final String playUrl = url;
            main.post(() -> {
                // The user may have moved on while we resolved.
                if (currentIndex != index || index >= queue.size()
                        || queue.get(index) != track) return;
                loading = false;
                if (playUrl == null || playUrl.isEmpty()) {
                    TvLog.log("music resolve FAILED " + track.videoId);
                    broadcast("error");
                    // Skip a dead track instead of stalling.
                    next();
                    return;
                }
                if (!mpvReady) {
                    broadcast("error");
                    return;
                }
                if (!requestFocus()) {
                    TvLog.log("music audio focus denied");
                }
                acquireLocks();
                suppressEndFile = true;
                try {
                    MPVLib.command(new String[]{"loadfile", playUrl, "replace"});
                    MPVLib.setPropertyBoolean("pause", false);
                } catch (Throwable t) {
                    TvLog.log("music loadfile FAILED: " + t);
                    broadcast("error");
                    return;
                }
                playing = true;
                updateNotification();
                broadcast("playing");
                prefetchNext();
            });
        });
    }

    /** Resolve the next track's audio URL now, so Next is instant. */
    private void prefetchNext() {
        if (currentIndex < 0 || currentIndex + 1 >= queue.size()) return;
        final MusicTrack next = queue.get(currentIndex + 1);
        if (prefetch.containsKey(next.videoId)) return;
        worker.execute(() -> {
            IptvPlaylist.Resolved r = YtDlpResolver.resolve(
                    MusicService.this, next.videoId);
            if (r != null) {
                String url = (r.audioUrl != null && !r.audioUrl.isEmpty())
                        ? r.audioUrl : r.videoUrl;
                if (url != null && !url.isEmpty()) {
                    synchronized (prefetch) {
                        prefetch.put(next.videoId, url);
                    }
                }
            }
        });
    }

    private void toggle() {
        if (currentIndex < 0 || currentIndex >= queue.size()) return;
        if (loading) return;
        if (playing) {
            try { MPVLib.setPropertyBoolean("pause", true); } catch (Throwable ignored) {}
            playing = false;
            releaseLocks();
            updateNotification();
            broadcast("paused");
        } else {
            if (!requestFocus()) return;
            try { MPVLib.setPropertyBoolean("pause", false); } catch (Throwable ignored) {}
            playing = true;
            acquireLocks();
            updateNotification();
            broadcast("playing");
        }
    }

    private void next() {
        if (queue.isEmpty()) return;
        if (currentIndex + 1 < queue.size()) {
            playIndex(currentIndex + 1);
        } else {
            // End of queue — stop, keep the service so the user
            // can pick another song from the notification.
            stopPlayback();
        }
    }

    private void prev() {
        if (queue.isEmpty()) return;
        if (currentIndex > 0) {
            playIndex(currentIndex - 1);
        }
    }

    private void stopPlayback() {
        try { MPVLib.command(new String[]{"stop"}); } catch (Throwable ignored) {}
        playing = false;
        loading = false;
        releaseLocks();
        abandonFocus();
        updateNotification();
        broadcast("stopped");
    }

    // ---- mpv events (arrive on mpv's thread; hop to main) ----

    @Override public void event(int eventId) {
        if (eventId == EVENT_END_FILE) {
            main.post(() -> {
                if (suppressEndFile) {
                    suppressEndFile = false;
                    return;
                }
                // Natural end of track — advance.
                if (playing) next();
            });
        } else if (eventId == EVENT_FILE_LOADED) {
            main.post(() -> {
                if (playing) {
                    updateNotification();
                    broadcast("playing");
                }
            });
        }
    }

    @Override public void eventProperty(String property) {}
    @Override public void eventProperty(String property, long value) {}
    @Override public void eventProperty(String property, double value) {}
    @Override public void eventProperty(String property, boolean value) {}
    @Override public void eventProperty(String property, String value) {}

    // ---- audio focus (pause on loss; never on becoming-noisy) ----

    private boolean requestFocus() {
        if (hasFocus) return true;
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
            focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(attrs)
                    .setOnAudioFocusChangeListener(focusChange -> {
                        if (focusChange == AudioManager.AUDIOFOCUS_LOSS
                                || focusChange == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                            if (playing) toggle();
                        } else if (focusChange == AudioManager.AUDIOFOCUS_GAIN) {
                            if (!playing && !loading && currentIndex >= 0) toggle();
                        }
                    })
                    .build();
            int r = audioManager.requestAudioFocus(focusRequest);
            hasFocus = (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED);
            return hasFocus;
        } catch (Throwable t) {
            return true; // focus is best-effort; play anyway
        }
    }

    private void abandonFocus() {
        if (focusRequest != null) {
            try { audioManager.abandonAudioFocusRequest(focusRequest); } catch (Throwable ignored) {}
            focusRequest = null;
        }
        hasFocus = false;
    }

    // ---- wake / wifi locks (the sleep survival) ----

    private void acquireLocks() {
        try {
            if (wakeLock != null && !wakeLock.isHeld()) wakeLock.acquire();
        } catch (Throwable ignored) {}
        try {
            if (wifiLock != null && !wifiLock.isHeld()) wifiLock.acquire();
        } catch (Throwable ignored) {}
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {}
        try {
            if (wifiLock != null && wifiLock.isHeld()) wifiLock.release();
        } catch (Throwable ignored) {}
    }

    // ---- notification ----

    private void createChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                    "Cahaya Music", NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Music playback");
            NotificationManager nm = (NotificationManager)
                    getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(ch);
        }
    }

    private PendingIntent actionIntent(String action) {
        Intent i = new Intent(this, MusicService.class);
        i.setAction(action);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getService(this, action.hashCode(), i, flags);
    }

    private Notification buildNotification(String title, String text, boolean showPause) {
        Intent open = new Intent(this, MusicActivity.class);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent content = PendingIntent.getActivity(
                this, 0, open, flags);
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL_ID);
        } else {
            b = new Notification.Builder(this);
        }
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(content)
                .setOngoing(true)
                .addAction(android.R.drawable.ic_media_previous, "Prev",
                        actionIntent(ACTION_PREV))
                .addAction(showPause ? android.R.drawable.ic_media_pause
                                : android.R.drawable.ic_media_play,
                        showPause ? "Pause" : "Play", actionIntent(ACTION_TOGGLE))
                .addAction(android.R.drawable.ic_media_next, "Next",
                        actionIntent(ACTION_NEXT))
                .addAction(android.R.drawable.ic_media_play, "Stop",
                        actionIntent(ACTION_STOP));
        return b.build();
    }

    private void updateNotification() {
        String title = "Cahaya Music";
        String text = "Ready";
        boolean showPause = false;
        if (currentIndex >= 0 && currentIndex < queue.size()) {
            MusicTrack t = queue.get(currentIndex);
            title = t.title;
            text = t.artist.isEmpty() ? (loading ? "Loading…" : "Cahaya Music")
                    : t.artist + (loading ? " — Loading…" : "");
            showPause = playing;
        }
        NotificationManager nm = (NotificationManager)
                getSystemService(Context.NOTIFICATION_SERVICE);
        nm.notify(NOTIF_ID, buildNotification(title, text, showPause));
    }

    private void broadcast(String state) {
        Intent i = new Intent(BROADCAST_STATE);
        i.putExtra(EXTRA_STATE, state);
        if (currentIndex >= 0 && currentIndex < queue.size()) {
            MusicTrack t = queue.get(currentIndex);
            i.putExtra(EXTRA_TITLE, t.title);
            i.putExtra(EXTRA_ARTIST, t.artist);
            i.putExtra(EXTRA_INDEX, currentIndex);
            i.putExtra(EXTRA_VIDEO_ID, t.videoId);
        } else {
            i.putExtra(EXTRA_INDEX, -1);
        }
        sendBroadcast(i);
    }

    @Override
    public void onDestroy() {
        try { MPVLib.command(new String[]{"stop"}); } catch (Throwable ignored) {}
        try { MPVLib.destroy(); } catch (Throwable ignored) {}
        releaseLocks();
        abandonFocus();
        worker.shutdownNow();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
