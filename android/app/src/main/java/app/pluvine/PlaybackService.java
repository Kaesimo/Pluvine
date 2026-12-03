package app.pluvine;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ServiceInfo;
import android.media.MediaMetadata;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

/**
 * Foreground service that keeps the WebView process alive while rain is
 * playing — and stays up while paused, so the lock-screen / quick-settings
 * session survives a pause and resume works without reopening the app.
 *
 * The notification and the MediaSession are two views of one state; both are
 * updated from applyState(). Transport taps (notification actions, lock
 * screen, headset buttons) all arrive as broadcasts handled twice: this
 * service updates the native surface, MainActivity's receiver routes the
 * event into the WebView so the engine follows.
 *
 * Audio focus is deliberately NOT requested here. Chromium's WebView already
 * owns it per-WebContents (content's AudioFocusDelegate): it requests system
 * focus when its media becomes audible, suspends media on focus loss, and
 * resumes on focus regain. A second focus request from this service would be
 * another focus client in the same package — our gain would hand a focus
 * loss to the WebView's delegate and silence the very playback this service
 * exists to protect.
 */
public class PlaybackService extends Service {

    public static final String ACTION_START = "app.pluvine.action.START";
    public static final String ACTION_STOP = "app.pluvine.action.STOP";
    public static final String ACTION_PAUSE = "app.pluvine.action.PAUSE";
    public static final String ACTION_PLAY = "app.pluvine.action.PLAY";

    private static final String CHANNEL_ID = "playback";
    private static final int NOTIFICATION_ID = 1;
    private static final String WAKE_LOCK_TAG = "Pluvine:playback";
    private static final long WAKE_LOCK_TIMEOUT_MS = 12L * 60L * 60L * 1000L;

    /**
     * In-process handle so the plugin can update a running service directly.
     * startForegroundService() is blocked from the background on Android 12+,
     * and pause/resume from the lock screen or a notification happens exactly
     * there — while a plain method call to an already-foreground service is
     * never restricted.
     */
    @Nullable
    private static volatile PlaybackService instance;

    @Nullable
    static PlaybackService running() {
        return instance;
    }

    private PowerManager.WakeLock wakeLock;
    private MediaSession mediaSession;
    private boolean playing = true;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());

    /** Native half of a transport tap; the WebView half is MainActivity's receiver. */
    private final BroadcastReceiver transportReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            String action = intent.getAction();
            if (ACTION_STOP.equals(action)) {
                stopPlayback();
            } else if (ACTION_PAUSE.equals(action)) {
                applyState(false);
            } else if (ACTION_PLAY.equals(action)) {
                applyState(true);
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        createNotificationChannel();
        createMediaSession();

        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_PLAY);
        filter.addAction(ACTION_PAUSE);
        filter.addAction(ACTION_STOP);
        ContextCompat.registerReceiver(
            this,
            transportReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        );
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;

        if (ACTION_STOP.equals(action)) {
            stopPlayback();
            return START_NOT_STICKY;
        }

        // START (or no action) means play; PAUSE means keep the service but
        // go quiet. The service is never restarted by the system
        // (START_NOT_STICKY): a dead service is rebuilt from JS on next play.
        applyState(!ACTION_PAUSE.equals(action));
        return START_NOT_STICKY;
    }

    /**
     * The single path for every state change: foreground notification, wake
     * lock, and lock-screen session all follow it. Idempotent — calling it
     * with the current state is a no-op beyond re-posting the notification.
     *
     * Package-private: called directly by PlaybackServicePlugin on the main
     * thread (same process), because starting a foreground service from the
     * background is restricted while updating a running one is not.
     */
    void applyState(boolean shouldPlay) {
        playing = shouldPlay;
        startInForeground();
        if (playing) {
            acquireWakeLock();
        } else {
            releaseWakeLock();
        }
        updateSessionState();
    }

    /** Main-thread entry for direct calls from the plugin. */
    void applyStateOnMain(boolean shouldPlay) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            applyState(shouldPlay);
        } else {
            mainHandler.post(() -> applyState(shouldPlay));
        }
    }

    private void startInForeground() {
        Notification notification = buildNotification();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            );
        } else {
            startForeground(NOTIFICATION_ID, notification);
        }
    }

    private Notification buildNotification() {
        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_pluvine)
            .setContentTitle("Pluvine")
            .setContentIntent(openPending())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE);

        if (playing) {
            builder
                .setContentText("Rain playing")
                .addAction(0, "Pause", broadcastPending(ACTION_PAUSE, 1));
        } else {
            builder
                .setContentText("Paused")
                .addAction(0, "Play", broadcastPending(ACTION_PLAY, 2));
        }
        // Stop is always offered: it is the escape hatch, and unlike pause it
        // must work even when the WebView is already gone (the service's own
        // receiver stops the service regardless).
        builder.addAction(0, "Stop", broadcastPending(ACTION_STOP, 3));
        return builder.build();
    }

    private PendingIntent openPending() {
        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        return PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    private PendingIntent broadcastPending(String action, int requestCode) {
        Intent intent = new Intent(action).setPackage(getPackageName());
        return PendingIntent.getBroadcast(
            this,
            requestCode,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );
    }

    // -- lock screen / quick settings ----------------------------------------

    /**
     * Platform MediaSession: navigator.mediaSession has no support in Android
     * WebView (MDN compat), so the lock-screen and quick-settings controls
     * are native. Callbacks are plain broadcasts — the same path the
     * notification actions use — so one code chain serves both surfaces.
     */
    private void createMediaSession() {
        // No setFlags(): FLAG_HANDLES_MEDIA_BUTTONS and
        // FLAG_HANDLES_TRANSPORT_CONTROLS are deprecated no-ops — every
        // session handles transport controls now, which is exactly what the
        // callback below is for.
        mediaSession = new MediaSession(this, "pluvine");
        mediaSession.setSessionActivity(openPending());
        mediaSession.setCallback(new MediaSession.Callback() {
            @Override
            public void onPlay() {
                dispatchTransport(ACTION_PLAY);
            }

            @Override
            public void onPause() {
                dispatchTransport(ACTION_PAUSE);
            }

            @Override
            public void onStop() {
                dispatchTransport(ACTION_STOP);
            }
        });
        // No duration/position: the loops are endless, and a fake progress
        // bar would be a fake number.
        mediaSession.setMetadata(
            new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, "Pluvine")
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION, "Ambient rain mixer")
                .build()
        );
        mediaSession.setActive(true);
        updateSessionState();
    }

    private void dispatchTransport(String action) {
        sendBroadcast(new Intent(action).setPackage(getPackageName()));
    }

    private void updateSessionState() {
        if (mediaSession == null) return;
        long actions =
            PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_STOP;
        mediaSession.setPlaybackState(
            new PlaybackState.Builder()
                .setActions(actions)
                .setState(
                    playing ? PlaybackState.STATE_PLAYING : PlaybackState.STATE_PAUSED,
                    0L,
                    playing ? 1.0f : 0f
                )
                .build()
        );
    }

    // -- notification channel / wake lock ------------------------------------

    private void createNotificationChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager manager = getSystemService(NotificationManager.class);
        if (manager == null) return;

        NotificationChannel channel = new NotificationChannel(
            CHANNEL_ID,
            "Playback",
            NotificationManager.IMPORTANCE_LOW
        );
        channel.setDescription("Keeps rain playing while the screen is off.");
        channel.setShowBadge(false);
        manager.createNotificationChannel(channel);
    }

    private void acquireWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) return;
        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power == null) return;

        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG);
        wakeLock.setReferenceCounted(false);
        // Audio playback normally holds its own wake lock; this one also keeps
        // the wall-clock sleep timer and the loop scheduler running. The cap is
        // a safety net, not the normal way playback ends. Released while paused:
        // a paused session has no timers to keep alive.
        wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS);
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        wakeLock = null;
    }

    private void stopPlayback() {
        releaseWakeLock();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    @Override
    public void onDestroy() {
        try {
            unregisterReceiver(transportReceiver);
        } catch (IllegalArgumentException ignored) {
            // onCreate failed before the receiver was registered.
        }
        if (mediaSession != null) {
            mediaSession.release();
            mediaSession = null;
        }
        releaseWakeLock();
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
