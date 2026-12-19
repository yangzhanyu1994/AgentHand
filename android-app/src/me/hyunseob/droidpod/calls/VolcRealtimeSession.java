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
    private final List<byte[]> audioQueue = new ArrayList<>();
    private boolean audioActive;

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
                    synchronized (VolcRealtimeSession.this) {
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
            if (phase != Phase.ACTIVE) {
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

    public synchronized boolean sendPcm16(byte[] bytes, int count) {
        if (phase != Phase.ACTIVE || muted || count < 2 || count > bytes.length
                || count > VolcRealtimeProtocol.MAX_INPUT_BYTES || (count % 2) != 0) {
            return false;
        }
        try {
            return sendRaw(VolcRealtimeProtocol.audio(nextId(), bytes, count));
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean sendGreeting(String text) {
        if (phase != Phase.ACTIVE || text == null || text.trim().isEmpty() || text.length() > 1024) return false;
        try {
            return sendRaw(VolcRealtimeProtocol.greeting(nextId(), text));
        } catch (Exception e) {
            return false;
        }
    }

    public synchronized boolean setMuted(boolean value) {
        if (phase != Phase.ACTIVE || muted == value) return phase == Phase.ACTIVE;
        try {
            if (sendRaw(VolcRealtimeProtocol.mute(nextId(), value))) {
                muted = value;
                return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private synchronized boolean sendRaw(String json) {
        if (socket == null || phase == Phase.ENDED) return false;
        return socket.sendText(json);
    }

    private synchronized void handleFrame(String text) {
        VolcRealtimeProtocol.Frame frame = VolcRealtimeProtocol.parse(text);
        if (frame == null) {
            if (phase == Phase.CREATING || phase == Phase.ACTIVE) {
                end(new RealtimeError(Kind.PROTOCOL, null));
            }
            return;
        }
        String type = frame.type;
        events.onEvent(type);
        if (VolcRealtimeProtocol.SESSION_CREATED.equals(type) && phase == Phase.CREATING) {
            phase = Phase.ACTIVE;
            ready.countDown();
        } else if (VolcRealtimeProtocol.SESSION_CLOSED.equals(type)) {
            end(null);
        } else if (VolcRealtimeProtocol.ERROR.equals(type)) {
            Long code = frame.errorCode;
            Kind kind = code != null && (code == 401L || code == 403L) ? Kind.AUTH
                    : code != null && code == 429L ? Kind.RATE_LIMITED : Kind.PROVIDER;
            end(new RealtimeError(kind, code));
        }
        if (phase != Phase.ACTIVE) return;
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

    private synchronized void end(RealtimeError error) {
        if (phase == Phase.ENDED) return;
        phase = Phase.ENDED;
        if (error != null) lastError = error;
        ready.countDown();
        if (socket != null) {
            try {
                socket.close();
            } catch (Exception ignored) {
            }
            socket = null;
        }
        if (error != null) events.onError(error);
        events.onClosed();
    }

    private void abort(RealtimeError error) {
        end(error);
    }

    @Override
    public synchronized void close() {
        if (phase == Phase.ENDED) return;
        try {
            if (phase == Phase.ACTIVE || phase == Phase.CREATING) {
                phase = Phase.ENDING;
                sendRaw(VolcRealtimeProtocol.close(nextId()));
            }
        } catch (Exception ignored) {
        }
        end(null);
    }
}