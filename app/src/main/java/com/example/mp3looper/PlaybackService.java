package com.example.mp3looper;

import android.annotation.SuppressLint;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Looper;
import android.os.Message;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.TextUtils;
import android.util.Log;
import android.widget.Toast;

import java.io.File;

/**
 * Loops the saved MP3 forever.
 *
 * <p>Reliability rules baked into this class (each one fixes an observed failure):</p>
 * <ul>
 *   <li>Foreground service + ongoing notification, so low-RAM killers skip us.</li>
 *   <li>All MediaPlayer work happens on one worker thread: {@code prepare()} on a cold
 *       SD card used to block (ANR / "app opened but stayed silent").</li>
 *   <li>Every call into MediaPlayer is inside a try/catch: on legacy players
 *       {@code setLooping()} and {@code start()} may throw, and one stray exception
 *       killed the whole process.</li>
 *   <li>{@code setLooping(true)}, an {@code onCompletion} restart after a completed seek,
 *       a timed seek-callback fallback, and the playback watchdog independently keep the
 *       loop closed.</li>
 *   <li>Partial wake lock + {@code setWakeMode()}: otherwise the CPU sleeps and
 *       playback stops a while after the screen goes off.</li>
 *   <li>A watchdog re-verifies every two seconds that audio is playing and its position
 *       is advancing: it first nudges a stalled player back with {@code start()} (no
 *       audible gap) and only then re-prepares. Failures retry with backoff instead of
 *       {@code stopSelf()} - a missing file right after boot is normal, because storage
 *       mounts after BOOT_COMPLETED.</li>
 * </ul>
 */
public class PlaybackService extends Service implements MediaPlayer.OnPreparedListener,
        MediaPlayer.OnCompletionListener, MediaPlayer.OnSeekCompleteListener,
        MediaPlayer.OnErrorListener, MediaPlayer.OnInfoListener,
        AudioManager.OnAudioFocusChangeListener {

    private static final String TAG = "Mp3Looper";

    private static final int NOTIFICATION_ID = 7;
    private static final String CHANNEL_ID = "mp3_looper_playback";
    private static final String WAKE_LOCK_TAG = "Mp3Looper::PlaybackService";

    static final String ACTION_PLAY = "com.example.mp3looper.action.PLAY";
    static final String ACTION_FORCE_RESTART = "com.example.mp3looper.action.FORCE_RESTART";
    static final String ACTION_STOP = "com.example.mp3looper.action.STOP";

    private static final int MSG_PLAY = 1;
    private static final int MSG_FORCE_RESTART = 2;
    private static final int MSG_CHECK = 3;
    private static final int MSG_STOP = 4;
    private static final int MSG_SEAM_CHECK = 5;

    /** How often the watchdog verifies that audio is really going out. */
    private static final long CHECK_INTERVAL_MS = 2_000L;
    /** Safety net in case the whole process gets killed and START_STICKY never runs. */
    private static final long RESTART_ALARM_MS = 5 * 60_000L;
    /** Used when a background start is denied: try again shortly via the alarm. */
    private static final long BACKGROUND_RETRY_MS = 10_000L;
    /** Extra time allowed for codec/seek work before the expected end-of-file seam. */
    private static final long SEAM_GRACE_MS = 1_000L;
    /** If neither onCompletion nor onSeekComplete arrives, force the restart ourselves. */
    private static final long SEEK_CALLBACK_FALLBACK_MS = 750L;
    /** Avoid treating a brief decoder transition at startup as a stalled player. */
    private static final long ALIVE_GRACE_MS = 1_000L;
    /** A playing flag without position progress for this long means the decoder stalled. */
    private static final long MAX_POSITION_STALL_MS = 10_000L;
    private static final long TOAST_THROTTLE_MS = 60_000L;
    private static final long RESUME_AFTER_FOCUS_MS = 1_000L;
    /** A player that needs reviving this often is broken: re-prepare instead. */
    private static final int MAX_REVIVE_ATTEMPTS = 3;

    private static final long[] RETRY_DELAYS_MS =
            {3_000L, 10_000L, 30_000L, 60_000L, 3 * 60_000L, 10 * 60_000L};

    private static volatile boolean sIsPlaying;
    private static volatile String sLastError;

    private HandlerThread workerThread;
    private Handler worker;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    private MediaPlayer mediaPlayer;
    private PowerManager.WakeLock wakeLock;
    private String currentPath;
    private boolean prepared;
    private boolean restartAfterSeek;
    private int durationMs;
    private int lastPositionMs;
    private long lastProgressAt;
    private int failureCount;
    private int reviveCount;
    private long lastStartedAt;
    private long lastToastAt;

    // ------------------------------------------------------------------ public API

    /** Makes sure the loop is running; a no-op when it already is. */
    static void start(Context context) {
        start(context, ACTION_PLAY);
    }

    /** @param forceRestart true re-creates the player even if audio is currently running. */
    static void start(Context context, boolean forceRestart) {
        start(context, forceRestart ? ACTION_FORCE_RESTART : ACTION_PLAY);
    }

    static void stop(Context context) {
        Prefs.setUserStopped(context, true);
        start(context, ACTION_STOP);
    }

    static boolean isPlaying() {
        return sIsPlaying;
    }

    static String getLastError() {
        return sLastError;
    }

    private static void start(Context context, String action) {
        Intent intent = new Intent(context, PlaybackService.class).setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent);
            } else {
                context.startService(intent);
            }
        } catch (IllegalStateException exception) {
            // Android 8+/12+ background-start limits: retry through the alarm instead of crashing.
            Log.w(TAG, "Background start denied (" + action + "), falling back to alarm", exception);
            if (!ACTION_STOP.equals(action)) {
                RestartScheduler.scheduleOnce(context, BACKGROUND_RETRY_MS);
            }
        } catch (SecurityException exception) {
            Log.w(TAG, "Start denied (" + action + "), falling back to alarm", exception);
            if (!ACTION_STOP.equals(action)) {
                RestartScheduler.scheduleOnce(context, BACKGROUND_RETRY_MS);
            }
        }
    }

    // ------------------------------------------------------------------ lifecycle

    @Override
    public void onCreate() {
        super.onCreate();
        workerThread = new HandlerThread("mp3-looper-playback");
        workerThread.start();
        worker = new WorkerHandler(workerThread.getLooper(), this);
        // Post the notification before anything slow happens: Android 8+ kills a
        // startForegroundService() that does not go foreground within ~5 seconds.
        startInForeground();
        RestartScheduler.scheduleOnce(this, RESTART_ALARM_MS);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        // Idempotent, and required again when the system redelivers a start after a kill.
        startInForeground();
        String action = intent == null ? null : intent.getAction();
        if (ACTION_STOP.equals(action)) {
            send(MSG_STOP, 0L);
        } else if (ACTION_FORCE_RESTART.equals(action)) {
            send(MSG_FORCE_RESTART, 0L);
        } else {
            send(MSG_PLAY, 0L);
        }
        // START_STICKY: if the system ever kills us it restarts the service and the
        // saved path is re-read from preferences, so playback resumes on its own.
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        if (worker != null) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    removeWatchdog();
                    releasePlayer();
                    if (workerThread != null) {
                        workerThread.quit();
                    }
                }
            });
        }
        stopForeground(true);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        // Swiping the card away must not stop the loop; the watchdog keeps it alive.
        RestartScheduler.scheduleOnce(this, RESTART_ALARM_MS);
        super.onTaskRemoved(rootIntent);
    }

    // ------------------------------------------------------------------ MediaPlayer callbacks
    // Delivered on the worker thread because that is where the player was created.

    @Override
    public void onPrepared(MediaPlayer player) {
        if (player != mediaPlayer || sIsPlaying) {
            return;
        }
        prepared = true;
        if (!startPlayer(player)) {
            retryLater(R.string.error_cannot_play);
        }
    }

    @Override
    public void onCompletion(MediaPlayer player) {
        if (player != mediaPlayer || !prepared) {
            return;
        }
        Log.i(TAG, "Completion reached, closing the loop");
        restartAtBeginning(player);
    }

    @Override
    public void onSeekComplete(MediaPlayer player) {
        if (player != mediaPlayer || !restartAfterSeek) {
            return;
        }
        worker.removeMessages(MSG_SEAM_CHECK);
        restartAfterSeek = false;
        if (!startPlayer(player)) {
            retryLater(R.string.error_cannot_play);
        }
    }

    private void restartAtBeginning(MediaPlayer player) {
        if (restartAfterSeek) {
            return;
        }
        restartAfterSeek = true;
        try {
            player.seekTo(0);
            worker.removeMessages(MSG_SEAM_CHECK);
            worker.sendEmptyMessageDelayed(MSG_SEAM_CHECK, SEEK_CALLBACK_FALLBACK_MS);
        } catch (Exception exception) {
            restartAfterSeek = false;
            Log.w(TAG, "Seek to loop boundary failed, re-preparing", exception);
            send(MSG_PLAY, 0L);
        }
    }

    @Override
    public boolean onError(MediaPlayer player, int what, int extra) {
        if (player != mediaPlayer) {
            return true;
        }
        Log.w(TAG, "MediaPlayer error what=" + what + " extra=" + extra);
        // Never give up: the audio server dying, a temporary file lock or an exotic
        // codec hiccup all recover on a later attempt.
        retryLater(R.string.error_cannot_play);
        return true;
    }

    @Override
    public boolean onInfo(MediaPlayer player, int what, int extra) {
        Log.d(TAG, "MediaPlayer info what=" + what + " extra=" + extra);
        return false;
    }

    @Override
    public void onAudioFocusChange(int focusChange) {
        // This app exists to make noise forever, so a transient loss (notification,
        // incoming call) is answered by taking focus back and resuming.
        Log.i(TAG, "Audio focus changed: " + focusChange);
        send(MSG_PLAY, RESUME_AFTER_FOCUS_MS);
    }

    // ------------------------------------------------------------------ worker thread

    /** Handles messages even while the service is being torn down. */
    private static class WorkerHandler extends Handler {
        private final PlaybackService service;

        WorkerHandler(Looper looper, PlaybackService service) {
            super(looper);
            this.service = service;
        }

        @Override
        public void handleMessage(Message message) {
            PlaybackService target = service;
            if (target == null) {
                return;
            }
            switch (message.what) {
                case MSG_PLAY:
                    target.evaluatePlayback(false);
                    break;
                case MSG_FORCE_RESTART:
                    target.failureCount = 0;
                    target.evaluatePlayback(true);
                    break;
                case MSG_CHECK:
                    target.evaluatePlayback(false);
                    if (target.prepared) {
                        target.scheduleWatchdog();
                    }
                    break;
                case MSG_SEAM_CHECK:
                    target.verifyLoopSeam();
                    break;
                case MSG_STOP:
                    target.releasePlayer();
                    target.removeWatchdog();
                    target.stopSelf();
                    break;
                default:
                    break;
            }
        }
    }

    private void send(int what, long delayMs) {
        Handler handler = worker;
        if (handler == null) {
            return;
        }
        handler.removeMessages(what);
        if (delayMs <= 0L) {
            handler.sendEmptyMessage(what);
        } else {
            handler.sendEmptyMessageDelayed(what, delayMs);
        }
    }

    private void scheduleWatchdog() {
        Handler handler = worker;
        if (handler == null) {
            return;
        }
        handler.removeMessages(MSG_CHECK);
        handler.sendEmptyMessageDelayed(MSG_CHECK, watchdogIntervalMs());
        RestartScheduler.scheduleOnce(this, RESTART_ALARM_MS);
    }

    private long watchdogIntervalMs() {
        if (durationMs > 0 && durationMs <= CHECK_INTERVAL_MS * 2L) {
            return Math.max(100L, Math.min(CHECK_INTERVAL_MS, durationMs / 4L));
        }
        return CHECK_INTERVAL_MS;
    }

    private void scheduleSeamCheck() {
        Handler handler = worker;
        if (handler == null || !prepared || durationMs <= 0) {
            return;
        }
        handler.removeMessages(MSG_SEAM_CHECK);
        long dueAt = lastStartedAt + durationMs + SEAM_GRACE_MS;
        long delayMs = Math.max(CHECK_INTERVAL_MS, dueAt - SystemClock.elapsedRealtime());
        handler.sendEmptyMessageDelayed(MSG_SEAM_CHECK, delayMs);
    }

    private void verifyLoopSeam() {
        MediaPlayer player = mediaPlayer;
        if (restartAfterSeek) {
            if (player == null || !prepared) {
                send(MSG_PLAY, 0L);
                return;
            }
            Log.w(TAG, "Seek callback missing; forcing the loop restart");
            restartAfterSeek = false;
            if (!startPlayer(player)) {
                retryLater(R.string.error_cannot_play);
            }
            return;
        }
        if (player == null || !prepared) {
            evaluatePlayback(false);
            return;
        }

        durationMs = readDuration(player);
        if (isLoopAlive(currentPath)) {
            scheduleSeamCheck();
            return;
        }

        Log.w(TAG, "Playback did not cross the expected loop seam; restarting");
        restartAtBeginning(player);
    }

    private void removeWatchdog() {
        Handler handler = worker;
        if (handler != null) {
            handler.removeMessages(MSG_CHECK);
            handler.removeMessages(MSG_SEAM_CHECK);
        }
    }

    /**
     * Single decision point used by the start path, the watchdog and every retry:
     * keep the running loop untouched, otherwise (re)build it.
     */
    private void evaluatePlayback(boolean forceRestart) {
        if (Prefs.isUserStopped(this)) {
            releasePlayer();
            stopSelf();
            return;
        }

        String savedPath = Prefs.loadMp3Path(this);
        if (TextUtils.isEmpty(savedPath)) {
            // Nothing selected yet - nothing to loop, let the service be reclaimed.
            releasePlayer();
            stopSelf();
            return;
        }

        if (!forceRestart && isLoopAlive(savedPath)) {
            failureCount = 0;
            sIsPlaying = true;
            sLastError = null;
            scheduleWatchdog();
            return;
        }

        // A prepared player for this very file that merely stalled (some legacy players
        // silently stop reporting "is playing") is cheaper and gap-free to nudge back.
        if (!forceRestart && savedPath.equals(currentPath) && prepared && revivePlayer()) {
            Log.i(TAG, "Resumed a stalled player without re-preparing");
            return;
        }

        File file = new File(savedPath);
        if (!file.isFile() || file.length() <= 0L) {
            // Very common right after boot (storage mounts later), or when the SD card /
            // USB drive is pulled out. Retrying beats dying silently.
            retryLater(R.string.error_file_missing);
            return;
        }
        if (!file.canRead()) {
            retryLater(R.string.error_file_unreadable);
            return;
        }

        play(savedPath);
    }

    private void play(String path) {
        releasePlayer();
        currentPath = path;
        try {
            MediaPlayer player = new MediaPlayer();
            mediaPlayer = player;
            player.setAudioStreamType(AudioManager.STREAM_MUSIC);
            player.setWakeMode(this, PowerManager.PARTIAL_WAKE_LOCK);
            player.setOnPreparedListener(this);
            player.setOnCompletionListener(this);
            player.setOnSeekCompleteListener(this);
            player.setOnErrorListener(this);
            player.setOnInfoListener(this);
            player.setDataSource(path);
            // Synchronous prepare keeps the state machine simple and, since this runs
            // on a worker thread, it cannot block the UI.
            player.prepare();
            durationMs = readDuration(player);
            prepared = true;
            if (!startPlayer(player)) {
                startFailed(path, new IllegalStateException("MediaPlayer.start() failed"));
                return;
            }
            reviveCount = 0;
            Log.i(TAG, "Looping " + path);
        } catch (Exception exception) {
            startFailed(path, exception);
        } catch (OutOfMemoryError error) {
            startFailed(path, error);
        }
    }

    private int readDuration(MediaPlayer player) {
        try {
            int value = player.getDuration();
            return value > 0 ? value : durationMs;
        } catch (Exception exception) {
            return durationMs;
        }
    }

    private int readPosition(MediaPlayer player) {
        try {
            return player.getCurrentPosition();
        } catch (Exception exception) {
            return -1;
        }
    }

    private boolean startPlayer(MediaPlayer player) {
        try {
            safeSetLooping(player);
            player.start();
            prepared = true;
            failureCount = 0;
            durationMs = readDuration(player);
            lastPositionMs = readPosition(player);
            lastProgressAt = SystemClock.elapsedRealtime();
            lastStartedAt = lastProgressAt;
            sIsPlaying = true;
            sLastError = null;
            acquireWakeLock();
            requestAudioFocus();
            scheduleWatchdog();
            scheduleSeamCheck();
            return true;
        } catch (Exception exception) {
            Log.w(TAG, "Could not start the prepared player", exception);
            return false;
        }
    }

    private void startFailed(String path, Throwable throwable) {
        Log.w(TAG, "Could not start looping " + path, throwable);
        retryLater(R.string.error_cannot_play);
    }

    /** Drops this attempt, tells the UI why, and schedules the next one with backoff. */
    private void retryLater(int messageResId) {
        noteError(messageResId);
        releasePlayer();
        // No watchdog while there is no player: the backoff timer below is the driver,
        // otherwise the periodic check would defeat the whole point of backing off.
        removeWatchdog();
        send(MSG_PLAY, nextRetryDelayMs());
        RestartScheduler.scheduleOnce(this, RESTART_ALARM_MS);
    }

    /** Legacy OEM players are inconsistent about setLooping - never let it abort playback. */
    private void safeSetLooping(MediaPlayer player) {
        try {
            player.setLooping(true);
        } catch (Exception exception) {
            Log.w(TAG, "setLooping unsupported, relying on onCompletion to close the loop", exception);
        }
    }

    /** True while the current player is audibly looping the requested file. */
    private boolean isLoopAlive(String path) {
        MediaPlayer player = mediaPlayer;
        if (player == null || !prepared || !path.equals(currentPath)) {
            return false;
        }
        if (restartAfterSeek) {
            return true;
        }
        long now = SystemClock.elapsedRealtime();
        try {
            if (!player.isPlaying()) {
                return false;
            }
            int positionMs = readPosition(player);
            if (positionMs >= 0) {
                observePlaybackPosition(positionMs, now);
            }
            if (now - lastStartedAt < ALIVE_GRACE_MS) {
                return true;
            }
            return positionMs < 0 || now - lastProgressAt <= MAX_POSITION_STALL_MS;
        } catch (IllegalStateException exception) {
            Log.w(TAG, "isPlaying() threw, treating player as dead", exception);
            return false;
        }
    }

    private void observePlaybackPosition(int positionMs, long now) {
        if (lastPositionMs < 0 || positionMs != lastPositionMs) {
            if (lastPositionMs >= 0 && positionMs < lastPositionMs) {
                lastStartedAt = now;
            }
            lastPositionMs = positionMs;
            lastProgressAt = now;
        }
    }

    /** Second recovery step: start() again on the existing prepared player. */
    private boolean revivePlayer() {
        MediaPlayer player = mediaPlayer;
        if (player == null || reviveCount >= MAX_REVIVE_ATTEMPTS || restartAfterSeek) {
            return false;
        }
        reviveCount++;
        if (startPlayer(player)) {
            Log.i(TAG, "Resumed a stalled player without re-preparing");
            return true;
        }
        Log.w(TAG, "Revive failed, will re-prepare");
        return false;
    }

    private long nextRetryDelayMs() {
        int index = Math.min(failureCount, RETRY_DELAYS_MS.length - 1);
        failureCount++;
        return RETRY_DELAYS_MS[index];
    }

    private void releasePlayer() {
        removeWatchdog();
        prepared = false;
        restartAfterSeek = false;
        durationMs = 0;
        lastPositionMs = -1;
        lastProgressAt = 0L;
        lastStartedAt = 0L;
        sIsPlaying = false;
        reviveCount = 0;
        currentPath = null;
        MediaPlayer player = mediaPlayer;
        mediaPlayer = null;
        if (player != null) {
            try {
                player.setOnErrorListener(null);
                player.setOnCompletionListener(null);
                player.setOnSeekCompleteListener(null);
                player.setOnPreparedListener(null);
                player.setOnInfoListener(null);
                player.stop();
            } catch (Exception ignored) {
                // Already stopped / released: nothing useful to do.
            }
            try {
                player.reset();
            } catch (Exception ignored) {
            }
            try {
                player.release();
            } catch (Exception ignored) {
            }
        }
        releaseWakeLock();
        abandonAudioFocus();
    }

    /** Records the failure for the UI and shows at most one toast per minute. */
    private void noteError(final int messageResId) {
        sLastError = getString(messageResId);
        sIsPlaying = false;
        long now = SystemClock.elapsedRealtime();
        if (now - lastToastAt < TOAST_THROTTLE_MS) {
            return;
        }
        lastToastAt = now;
        mainHandler.post(new Runnable() {
            @Override
            public void run() {
                Toast.makeText(PlaybackService.this, messageResId, Toast.LENGTH_SHORT).show();
            }
        });
    }

    // ------------------------------------------------------------------ wake lock / audio focus

    @SuppressLint("WakelockTimeout")
    private void acquireWakeLock() {
        try {
            if (wakeLock == null) {
                PowerManager powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (powerManager == null) {
                    return;
                }
                wakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG);
                wakeLock.setReferenceCounted(false);
            }
            if (!wakeLock.isHeld()) {
                // Held for as long as the loop is expected to run: the whole point of
                // the app is to survive the screen turning off.
                wakeLock.acquire();
            }
        } catch (Exception exception) {
            Log.w(TAG, "Unable to hold wake lock", exception);
        }
    }

    private void releaseWakeLock() {
        PowerManager.WakeLock held = wakeLock;
        if (held != null && held.isHeld()) {
            try {
                held.release();
            } catch (Exception ignored) {
            }
        }
    }

    private void requestAudioFocus() {
        try {
            AudioManager audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null) {
                audioManager.requestAudioFocus(this, AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN);
            }
        } catch (Exception exception) {
            Log.w(TAG, "requestAudioFocus failed", exception);
        }
    }

    private void abandonAudioFocus() {
        try {
            AudioManager audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
            if (audioManager != null) {
                audioManager.abandonAudioFocus(this);
            }
        } catch (Exception exception) {
            Log.w(TAG, "abandonAudioFocus failed", exception);
        }
    }

    // ------------------------------------------------------------------ notification

    private void startInForeground() {
        Intent notificationIntent = new Intent(this, MainActivity.class)
                .setAction(Intent.ACTION_MAIN)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);

        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            flags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent contentIntent = PendingIntent.getActivity(this, 0, notificationIntent, flags);

        ensureNotificationChannel();

        Notification.Builder builder = new Notification.Builder(this)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(getString(R.string.app_name))
                .setContentText(getString(R.string.notification_text))
                .setContentIntent(contentIntent)
                .setOngoing(true)
                .setWhen(0L);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            builder.setChannelId(CHANNEL_ID);
        }

        Notification notification;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.JELLY_BEAN) {
            // API 16+: quiet, expandable-less notification, and the build() entry point.
            builder.setPriority(Notification.PRIORITY_MIN);
            notification = builder.build();
        } else {
            // Android 4.0.x: setPriority()/build() do not exist yet.
            notification = builder.getNotification();
        }

        try {
            startForeground(NOTIFICATION_ID, notification);
        } catch (Exception exception) {
            // A notification channel race on some OEM builds must not lose playback.
            Log.w(TAG, "startForeground failed", exception);
        }
    }

    private void ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return;
        }
        try {
            NotificationManager notificationManager =
                    (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (notificationManager == null
                    || notificationManager.getNotificationChannel(CHANNEL_ID) != null) {
                return;
            }
            NotificationChannel channel = new NotificationChannel(CHANNEL_ID,
                    getString(R.string.app_name), NotificationManager.IMPORTANCE_LOW);
            channel.setShowBadge(false);
            channel.setSound(null, null);
            channel.enableVibration(false);
            notificationManager.createNotificationChannel(channel);
        } catch (Exception exception) {
            Log.w(TAG, "Unable to create notification channel", exception);
        }
    }
}
