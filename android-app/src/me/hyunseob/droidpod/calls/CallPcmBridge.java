package me.hyunseob.droidpod.calls;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bridges shell call PCM pipes with a Volc realtime session (Java threads, no coroutines). */
public final class CallPcmBridge implements Runnable {
    public interface Listener {
        void onTranscript(String role, String text, boolean isFinal);

        void onFailure(String message);

        default void onDownlinkFrame(int peak, long framesSent) { }
    }

    private final InputStream downlink;
    private final OutputStream uplink;
    private final VolcRealtimeSession session;
    private final String greeting;
    private final Listener listener;
    private final AtomicBoolean stop = new AtomicBoolean();
    private Thread thread;

    public CallPcmBridge(InputStream downlink, OutputStream uplink, VolcRealtimeSession session,
                         String greeting, Listener listener) {
        this.downlink = downlink;
        this.uplink = uplink;
        this.session = session;
        this.greeting = greeting == null ? "" : greeting;
        this.listener = listener;
    }

    public void start() {
        thread = new Thread(this, "droidpod-call-pcm");
        thread.setDaemon(true);
        thread.start();
    }

    public void requestStop() {
        stop.set(true);
        if (thread != null) thread.interrupt();
    }

    @Override
    public void run() {
        try {
            if (!session.setMuted(false) || (!greeting.isEmpty() && !session.sendGreeting(greeting))) {
                listener.onFailure("volc_greeting_rejected");
                return;
            }
            byte[] frame = new byte[VolcRealtimeProtocol.CHUNK_BYTES];
            int pos = 0;
            long framesSent = 0L;
            while (!stop.get()) {
                int n = downlink.read(frame, pos, frame.length - pos);
                if (n < 0) {
                    // 下行管道被 Shizuku 侧提前关闭时须上报失败，不能静默退出
                    if (!stop.get()) listener.onFailure("downlink_eof");
                    break;
                }
                if (n == 0) continue;
                pos += n;
                if (pos == frame.length) {
                    int peak = pcmPeak(frame, pos);
                    if (!session.sendPcm16(frame, pos)) {
                        listener.onFailure("volc_pcm_stopped");
                        break;
                    }
                    framesSent++;
                    listener.onDownlinkFrame(peak, framesSent);
                    pos = 0;
                }
            }
        } catch (Exception e) {
            if (!stop.get()) listener.onFailure(e.getClass().getSimpleName());
        }
    }

    public void writeAssistantPcm(byte[] pcm) {
        try {
            uplink.write(pcm);
        } catch (Exception e) {
            if (!stop.get()) listener.onFailure("uplink_write_" + e.getClass().getSimpleName());
        }
    }

    private static int pcmPeak(byte[] bytes, int length) {
        int max = 0;
        for (int i = 0; i < length - 1; i += 2) {
            int sample = (short) ((bytes[i] & 0xff) | (bytes[i + 1] << 8));
            int abs = sample == Short.MIN_VALUE ? 32768 : Math.abs(sample);
            if (abs > max) max = abs;
        }
        return max;
    }
}