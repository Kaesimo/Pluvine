package app.pluvine;

import android.content.Intent;

import androidx.core.content.ContextCompat;

import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

/**
 * JS bridge for the Android playback foreground service.
 *
 * start/pause prefer a direct call into the running service: Android 12+
 * blocks startForegroundService() from the background, and pause/resume from
 * the lock screen or a notification happens exactly there. Only the very
 * first start (which follows user interaction, i.e. the foreground) needs the
 * intent path; stop is a plain stopService(), never restricted.
 */
@CapacitorPlugin(name = "PlaybackService")
public class PlaybackServicePlugin extends Plugin {

    @PluginMethod
    public void start(PluginCall call) {
        PlaybackService service = PlaybackService.running();
        if (service != null) {
            service.applyStateOnMain(true);
            call.resolve();
            return;
        }

        Intent intent = new Intent(getContext(), PlaybackService.class);
        intent.setAction(PlaybackService.ACTION_START);
        ContextCompat.startForegroundService(getContext(), intent);
        call.resolve();
    }

    @PluginMethod
    public void pause(PluginCall call) {
        PlaybackService service = PlaybackService.running();
        if (service != null) {
            service.applyStateOnMain(false);
            call.resolve();
            return;
        }

        // Service not created yet (a start is still in flight) — deliver the
        // intent instead. If the platform blocks a background start there is
        // nothing running to update anyway; JS treats this as best-effort.
        try {
            Intent intent = new Intent(getContext(), PlaybackService.class);
            intent.setAction(PlaybackService.ACTION_PAUSE);
            ContextCompat.startForegroundService(getContext(), intent);
        } catch (RuntimeException ignored) {
            // Best-effort, same contract as start(): never fail the playback.
        }
        call.resolve();
    }

    @PluginMethod
    public void stop(PluginCall call) {
        getContext().stopService(new Intent(getContext(), PlaybackService.class));
        call.resolve();
    }
}
