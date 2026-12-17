package me.hyunseob.droidpod.display;

import android.app.NotificationManager;
import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 任务完成时的声振反馈：
 * - 响铃模式：清脆「叮」声 + 轻震一下；
 * - 震动模式：仅轻震一下；
 * - 静音或勿扰（完全静音/仅闹钟）：保持静默。
 */
final class CompletionFeedback {

    private static final int SAMPLE_RATE = 44100;
    private static final long PLAY_WAIT_MS = 380L;

    private static final ExecutorService EXEC = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "agenthand-cue");
        t.setDaemon(true);
        return t;
    });

    private static volatile short[] cachedDingPcm;

    private CompletionFeedback() {
    }

    static void playAsync(Context ctx) {
        if (ctx == null) return;
        final Context app = ctx.getApplicationContext();
        EXEC.execute(() -> playSync(app));
    }

    private static void playSync(Context ctx) {
        AudioManager am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;

        int ringerMode = am.getRingerMode();
        int dndFilter = PipPhysics.DND_ALL;
        NotificationManager nm = (NotificationManager) ctx.getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null) {
            try {
                dndFilter = nm.getCurrentInterruptionFilter();
            } catch (Throwable ignored) {
            }
        }

        PipPhysics.CompletionCue cue = PipPhysics.decideCompletionCue(ringerMode, dndFilter);
        if (cue == PipPhysics.CompletionCue.NONE) return;

        vibrateOnce(ctx);
        if (cue == PipPhysics.CompletionCue.SOUND_AND_VIBRATE) {
            try {
                if (am.getStreamVolume(AudioManager.STREAM_NOTIFICATION) <= 0) return;
            } catch (Throwable ignored) {
            }
            playDing();
        }
    }

    @SuppressWarnings("deprecation")
    private static void vibrateOnce(Context ctx) {
        try {
            Vibrator vibrator = null;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (vm != null) vibrator = vm.getDefaultVibrator();
            } else {
                vibrator = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator == null || !vibrator.hasVibrator()) return;

            VibrationEffect effect;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                try {
                    effect = VibrationEffect.createPredefined(VibrationEffect.EFFECT_CLICK);
                } catch (Throwable ignored) {
                    effect = VibrationEffect.createOneShot(24L, VibrationEffect.DEFAULT_AMPLITUDE);
                }
            } else {
                effect = VibrationEffect.createOneShot(24L, VibrationEffect.DEFAULT_AMPLITUDE);
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                VibrationAttributes attrs = VibrationAttributes.createForUsage(VibrationAttributes.USAGE_NOTIFICATION);
                vibrator.vibrate(effect, attrs);
            } else {
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build();
                vibrator.vibrate(effect, attrs);
            }
        } catch (Throwable ignored) {
        }
    }

    private static void playDing() {
        short[] pcm = cachedDingPcm;
        if (pcm == null) {
            pcm = PipPhysics.synthesizeDingPcm16(SAMPLE_RATE);
            cachedDingPcm = pcm;
        }
        AudioTrack track = null;
        try {
            AudioAttributes attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
            AudioFormat format = new AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build();
            track = new AudioTrack.Builder()
                    .setAudioAttributes(attrs)
                    .setAudioFormat(format)
                    .setBufferSizeInBytes(pcm.length * 2)
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .build();
            if (track.getState() != AudioTrack.STATE_INITIALIZED) return;
            track.write(pcm, 0, pcm.length);
            track.play();
            Thread.sleep(PLAY_WAIT_MS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        } finally {
            if (track != null) {
                try {
                    track.stop();
                } catch (Throwable ignored) {
                }
                try {
                    track.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }
}
