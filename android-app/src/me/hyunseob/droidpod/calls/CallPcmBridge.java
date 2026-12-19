package me.hyunseob.droidpod.calls;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bridges shell call PCM pipes with a Volc realtime session (Java threads, no coroutines). */
public final class CallPcmBridge implements Runnable {
    public interface Listener {
        void onTranscript(String role, String text, boolean isFinal);

        void onFailure(String message);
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
            while (!stop.get()) {
                int n = downlink.read(frame, pos, frame.length - pos);
                if (n < 0) break;
                if (n == 0) continue;
                pos += n;
                if (pos == frame.length) {
                    if (!session.sendPcm16(frame, pos)) {
                        listener.onFailure("volc_pcm_stopped");
                        break;
                    }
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
        } catch (Exception ignored) {
        }
    }
}