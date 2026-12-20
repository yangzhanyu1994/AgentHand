package me.hyunseob.droidpod.calls;

import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** One Volcengine realtime session over {@link SimpleWebSocket}. */
public final class VolcRealtimeSession implements AutoCloseable {
    public enum Kind { AUTH, RATE_LIMITED, TIMEOUT, NETWORK, PROTOCOL, PROVIDER, BACKPRESSURE }

    public static final class RealtimeError extends Exception {
        public final Kind kind;
        public final Long code;

        RealtimeError(Kind kind, Long code) {
            super("volc:" + kind.name().toLowerCase() + (code != null ? " (" + code + ")" : ""));
            this.kind = kind;
            this.code = code;
        }
    }

  public interface EventListener {
        void onUserSpeaking();

        void onUserTranscript(String text, boolean isFinal);

        void onAssistantAudio(byte[] pcm);

        void onAssistantText(String delta);

        default void onAssistantDone(String fullText) { }

        default void onEvent(String type) { }

        void onError(RealtimeError error);

        void onClosed();
    }

    private enum Phase { CONNECTING, CREATING, ACTIVE, ENDING, ENDED }

    private final Object stateLock = new Object();
    private final String systemPrompt;
    private final String speaker;
    private final EventListener events;
    private final AtomicLong seq = new AtomicLong();
    private final Handler main = new Handler(Looper.getMainLooper());
    private Phase phase = Phase.CONNECTING;
    private SimpleWebSocket socket;
    private CountDownLatch ready = new CountDownLatch(1);
    private volatile RealtimeError lastError;
    private boolean muted;

    public VolcRealtimeSession(String systemPrompt, String speaker, EventListener events) {
        this.systemPrompt = systemPrompt == null ? "" : systemPrompt;
        this.speaker = speaker == null || speaker.isEmpty()
                ? "zh_female_vv_jupiter_bigtts" : speaker;
        this.events = events;
    }

    public void connect(VolcRealtimeCredentials credentials, int timeoutMs) throws RealtimeError {
        try {
            URI uri = URI.create(VolcRealtimeProtocol.ENDPOINT);
            socket = new SimpleWebSocket(uri, credentials.headers(), new SimpleWebSocket.Listener() {
                @Override public void onOpen() {
                    synchronized (stateLock) {
                        phase = Phase.CREATING;
                    }
                    sendRaw(safeCreate());
                }

                @Override public void onText(String message) {
                    handleFrame(message);
                }

                @Override public void onClosed(int code, String reason) {
                    end(null);
                }

                @Override public void onFailure(Exception error) {
                    end(new RealtimeError(Kind.NETWORK, null));
                }
            });
            socket.connect(timeoutMs);
            if (!ready.await(timeoutMs, TimeUnit.MILLISECONDS)) {
                throw new RealtimeError(Kind.TIMEOUT, null);
            }
            Phase curPhase;
            synchronized (stateLock) {
                curPhase = phase;
            }
            if (curPhase != Phase.ACTIVE) {
                throw lastError != null ? lastError : new RealtimeError(Kind.PROVIDER, null);
            }
        } catch (RealtimeError e) {
            abort(e);
            throw e;
        } catch (Exception e) {
            RealtimeError err = classifyConnectException(e);
            abort(err);
            throw err;
        }
    }

    private static RealtimeError classifyConnectException(Exception e) {
        if (e instanceof java.net.SocketTimeoutException) {
            return new RealtimeError(Kind.TIMEOUT, null);
        }
        Long httpCode = VolcRealtimeProtocol.parseHandshakeHttpStatus(e != null ? e.getMessage() : null);
        if (httpCode != null) {
            if (httpCode == 401L || httpCode == 403L) return new RealtimeError(Kind.AUTH, httpCode);
            if (httpCode == 429L) return new RealtimeError(Kind.RATE_LIMITED, httpCode);
            if (httpCode >= 400L) return new RealtimeError(Kind.PROVIDER, httpCode);
        }
        return new RealtimeError(Kind.NETWORK, null);
    }

    private String safeCreate() {
        try {
            return VolcRealtimeProtocol.create(nextId(), systemPrompt, speaker);
        } catch (Exception e) {
            end(new RealtimeError(Kind.PROTOCOL, null));
            return "{}";
        }
    }

    public boolean sendPcm16(byte[] bytes, int count) {
        if (bytes == null || count < 2 || count > bytes.length
                || count > VolcRealtimeProtocol.MAX_INPUT_BYTES || (count % 2) != 0) {
            return false;
        }
        SimpleWebSocket sock;
        synchronized (stateLock) {
            if (phase != Phase.ACTIVE || muted || socket == null) return false;
            sock = socket;
        }
        try {
            return sock.sendText(VolcRealtimeProtocol.audio(nextId(), bytes, count));
        } catch (Exception e) {
            return false;
        }
    }

    public boolean sendGreeting(String text) {
        if (text == null || text.trim().isEmpty() || text.length() > 1024) return false;
        SimpleWebSocket sock;
        synchronized (stateLock) {
            if (phase != Phase.ACTIVE || socket == null) return false;
            sock = socket;
        }
        try {
            return sock.sendText(VolcRealtimeProtocol.greeting(nextId(), text));
        } catch (Exception e) {
            return false;
        }
    }

    public boolean setMuted(boolean value) {
        SimpleWebSocket sock;
        synchronized (stateLock) {
            if (phase != Phase.ACTIVE) return false;
            if (muted == value) return true;
            sock = socket;
            if (sock == null) return false;
        }
        try {
            if (sock.sendText(VolcRealtimeProtocol.mute(nextId(), value))) {
                synchronized (stateLock) {
                    if (phase == Phase.ACTIVE) muted = value;
                }
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private boolean sendRaw(String json) {
        SimpleWebSocket sock;
        synchronized (stateLock) {
            if (socket == null || phase == Phase.ENDED) return false;
            sock = socket;
        }
        return sock.sendText(json);
    }

    private void handleFrame(String text) {
        VolcRealtimeProtocol.Frame frame = VolcRealtimeProtocol.parse(text);
        if (frame == null) {
            boolean shouldFail;
            synchronized (stateLock) {
                shouldFail = phase == Phase.CREATING || phase == Phase.ACTIVE;
            }
            if (shouldFail) {
                end(new RealtimeError(Kind.PROTOCOL, null));
            }
            return;
        }
        String type = frame.type;
        events.onEvent(type);
        boolean activeNow;
        synchronized (stateLock) {
            if (VolcRealtimeProtocol.SESSION_CREATED.equals(type) && phase == Phase.CREATING) {
                phase = Phase.ACTIVE;
                ready.countDown();
            }
            activeNow = (phase == Phase.ACTIVE);
        }
        if (VolcRealtimeProtocol.SESSION_CLOSED.equals(type)) {
            end(null);
            return;
        }
        if (VolcRealtimeProtocol.ERROR.equals(type)) {
            Long code = frame.errorCode;
            Kind kind = code != null && (code == 401L || code == 403L) ? Kind.AUTH
                    : code != null && code == 429L ? Kind.RATE_LIMITED : Kind.PROVIDER;
            end(new RealtimeError(kind, code));
            return;
        }
        if (!activeNow) return;
        // 绝不在锁内派发外部回调，避免上行管道写背压阻塞 sendPcm16 下行消费
        if (VolcRealtimeProtocol.USER_STARTED.equals(type)) {
            events.onUserSpeaking();
        } else if (VolcRealtimeProtocol.USER_DELTA.equals(type)) {
            String delta = frame.delta;
            if (delta != null && !delta.isEmpty()) events.onUserTranscript(delta, false);
        } else if (VolcRealtimeProtocol.USER_COMPLETED.equals(type)) {
            String t = frame.transcript;
            if (t == null) t = frame.text;
            if (t != null && !t.isEmpty()) events.onUserTranscript(t, true);
        } else if (VolcRealtimeProtocol.AUDIO_DELTA.equals(type)) {
            byte[] pcm = VolcRealtimeProtocol.pcm(frame);
            if (pcm != null) events.onAssistantAudio(pcm);
        } else if (VolcRealtimeProtocol.TEXT_DELTA.equals(type)
                || VolcRealtimeProtocol.OUTPUT_AUDIO_TRANSCRIPT_DELTA.equals(type)) {
            String delta = frame.delta;
            if (delta != null && !delta.isEmpty()) events.onAssistantText(delta);
        } else if (VolcRealtimeProtocol.TEXT_DONE.equals(type)
                || VolcRealtimeProtocol.OUTPUT_AUDIO_TRANSCRIPT_DONE.equals(type)
                || VolcRealtimeProtocol.RESPONSE_DONE.equals(type)) {
            String full = frame.transcript != null ? frame.transcript : frame.text;
            events.onAssistantDone(full);
        }
    }

    private String nextId() {
        return "e" + seq.incrementAndGet();
    }

    private void end(RealtimeError error) {
        SimpleWebSocket toClose;
        synchronized (stateLock) {
            if (phase == Phase.ENDED) return;
            phase = Phase.ENDED;
            if (error != null) lastError = error;
            ready.countDown();
            toClose = socket;
            socket = null;
        }
        if (toClose != null) {
            try {
                toClose.close();
            } catch (Exception ignored) {
            }
        }
        if (error != null) events.onError(error);
        events.onClosed();
    }

    private void abort(RealtimeError error) {
        end(error);
    }

    @Override
    public void close() {
        SimpleWebSocket sock = null;
        synchronized (stateLock) {
            if (phase == Phase.ENDED) return;
            if (phase == Phase.ACTIVE || phase == Phase.CREATING) {
                phase = Phase.ENDING;
                sock = socket;
            }
        }
        if (sock != null) {
            try {
                sock.sendText(VolcRealtimeProtocol.close(nextId()));
            } catch (Exception ignored) {
            }
        }
        end(null);
    }
}