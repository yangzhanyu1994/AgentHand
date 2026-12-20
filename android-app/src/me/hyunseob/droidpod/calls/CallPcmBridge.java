package me.hyunseob.droidpod.calls;

import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 桥接 Shell 蜂窝 PCM 管道与火山实时语音会话：
 * 使用三条独立守护线程（下行读 / WebSocket 发送 / 上行写）与有界队列完全解耦，
 * 避免 TTS 突发下发撑满 64KB 内核管道时阻塞下行排空，根治 uplink_write_IOException。
 */
public final class CallPcmBridge implements Runnable {
    public interface Listener {
        void onTranscript(String role, String text, boolean isFinal);

        void onFailure(String message);

        default void onDownlinkFrame(int peak, long framesSent) { }
    }

    /** 下行最多缓存约 1.2s（60 × 20ms）实时语音，网络抖动时丢弃最旧帧保证实时且永不反压下行管道。 */
    private static final int MAX_DOWNLINK_FRAMES = 60;
    /** 上行最多缓存约 85s 的 24kHz 16-bit PCM（4MB），完整吸收 TTS 突发下发而不阻塞读线程。 */
    private static final int MAX_UPLINK_QUEUED_BYTES = 4 * 1024 * 1024;
    /** 单次写入内核管道的切片大小，便于打断或停止时快速响应。 */
    private static final int UPLINK_WRITE_CHUNK = 4096;

    private final InputStream downlink;
    private final OutputStream uplink;
    private final VolcRealtimeSession session;
    private final String greeting;
    private final Listener listener;
    private final AtomicBoolean stop = new AtomicBoolean();
    private final AtomicBoolean failed = new AtomicBoolean();
    private final ArrayBlockingQueue<byte[]> downQueue = new ArrayBlockingQueue<>(MAX_DOWNLINK_FRAMES);
    private final LinkedBlockingQueue<byte[]> upQueue = new LinkedBlockingQueue<>();
    private final AtomicInteger upQueuedBytes = new AtomicInteger();
    private volatile long upGeneration = 0L;
    private Thread downThread;
    private Thread wsTxThread;
    private Thread upThread;

    public CallPcmBridge(InputStream downlink, OutputStream uplink, VolcRealtimeSession session,
                         String greeting, Listener listener) {
        this.downlink = downlink;
        this.uplink = uplink;
        this.session = session;
        this.greeting = greeting == null ? "" : greeting;
        this.listener = listener;
    }

    public void start() {
        upThread = new Thread(this::runUplinkWriter, "droidpod-call-up");
        upThread.setDaemon(true);
        upThread.start();

        wsTxThread = new Thread(this::runVolcSender, "droidpod-call-ws-tx");
        wsTxThread.setDaemon(true);
        wsTxThread.start();

        downThread = new Thread(this, "droidpod-call-pcm");
        downThread.setDaemon(true);
        downThread.start();
    }

    public void requestStop() {
        stop.set(true);
        clearAssistantPlaybackQueue();
        downQueue.clear();
        if (downThread != null) downThread.interrupt();
        if (wsTxThread != null) wsTxThread.interrupt();
        if (upThread != null) upThread.interrupt();
    }

    /** 对方抢话打断时立即清空尚未送入内核管道的待播音频，避免干扰 flushCallAudio。 */
    public void clearAssistantPlaybackQueue() {
        upGeneration++;
        byte[] dropped;
        while ((dropped = upQueue.poll()) != null) {
            upQueuedBytes.addAndGet(-dropped.length);
        }
        upQueuedBytes.set(0);
    }

    private void reportFailure(String message) {
        if (!stop.get() && failed.compareAndSet(false, true)) {
            listener.onFailure(message);
        }
    }

    @Override
    public void run() {
        // 下行读线程只负责以最高优先级持续排空 Shizuku 下行管道，绝不在此线程做网络写或上行写
        try {
            byte[] frame = new byte[VolcRealtimeProtocol.CHUNK_BYTES];
            int pos = 0;
            while (!stop.get()) {
                int n = downlink.read(frame, pos, frame.length - pos);
                if (n < 0) {
                    if (!stop.get()) reportFailure("downlink_eof");
                    break;
                }
                if (n == 0) continue;
                pos += n;
                if (pos == frame.length) {
                    byte[] copy = new byte[frame.length];
                    System.arraycopy(frame, 0, copy, 0, frame.length);
                    while (!downQueue.offer(copy)) {
                        // 网络瞬时抖动时丢弃最旧一帧，严禁阻塞 downlink.read()
                        downQueue.poll();
                    }
                    pos = 0;
                }
            }
        } catch (Exception e) {
            if (!stop.get()) reportFailure(e.getClass().getSimpleName());
        }
    }

    private void runVolcSender() {
        try {
            if (!session.setMuted(false) || (!greeting.isEmpty() && !session.sendGreeting(greeting))) {
                reportFailure("volc_greeting_rejected");
                return;
            }
            long framesSent = 0L;
            while (!stop.get()) {
                byte[] frame = downQueue.poll(100, TimeUnit.MILLISECONDS);
                if (frame == null) continue;
                int peak = pcmPeak(frame, frame.length);
                if (!session.sendPcm16(frame, frame.length)) {
                    reportFailure("volc_pcm_stopped");
                    break;
                }
                framesSent++;
                listener.onDownlinkFrame(peak, framesSent);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!stop.get()) reportFailure(e.getClass().getSimpleName());
        }
    }

    public void writeAssistantPcm(byte[] pcm) {
        if (stop.get() || pcm == null || pcm.length == 0) return;
        while (upQueuedBytes.get() + pcm.length > MAX_UPLINK_QUEUED_BYTES) {
            byte[] dropped = upQueue.poll();
            if (dropped == null) {
                upQueuedBytes.set(0);
                break;
            }
            upQueuedBytes.addAndGet(-dropped.length);
        }
        if (upQueue.offer(pcm)) {
            upQueuedBytes.addAndGet(pcm.length);
        }
    }

    private void runUplinkWriter() {
        try {
            while (!stop.get()) {
                long gen = upGeneration;
                byte[] pcm = upQueue.poll(100, TimeUnit.MILLISECONDS);
                if (pcm == null) continue;
                upQueuedBytes.addAndGet(-pcm.length);
                int off = 0;
                while (off < pcm.length && !stop.get() && gen == upGeneration) {
                    int chunk = Math.min(UPLINK_WRITE_CHUNK, pcm.length - off);
                    uplink.write(pcm, off, chunk);
                    off += chunk;
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            if (!stop.get()) reportFailure("uplink_write_" + e.getClass().getSimpleName());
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
