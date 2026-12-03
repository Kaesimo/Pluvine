import { Capacitor, registerPlugin } from '@capacitor/core';

interface PlaybackServicePlugin {
  start(): Promise<void>;
  pause(): Promise<void>;
  stop(): Promise<void>;
}

const PlaybackService = registerPlugin<PlaybackServicePlugin>('PlaybackService');

/** What the Android service should be doing right now. */
export type BackgroundPlaybackState = 'playing' | 'paused' | 'stopped';

let last: BackgroundPlaybackState | null = null;

/**
 * Android keeps the WebView process alive through a mediaPlayback foreground
 * service while rain is playing. Without it the system freezes the app after
 * a few minutes in the background and the audio graph dies.
 *
 * The service also stays up while *paused* — that is what makes the
 * lock-screen controls survive a pause, so resume works without reopening
 * the app. On the web (and in Electron) this is a no-op.
 */
export function setBackgroundPlayback(state: BackgroundPlaybackState): void {
  if (!Capacitor.isNativePlatform()) return;
  if (state === last) return;

  last = state;
  const call =
    state === 'playing'
      ? PlaybackService.start()
      : state === 'paused'
        ? PlaybackService.pause()
        : PlaybackService.stop();
  void call.catch(() => {
    // Best-effort: a service failure must never stop the actual playback.
    // Reset so the next transition tries again.
    last = null;
  });
}
