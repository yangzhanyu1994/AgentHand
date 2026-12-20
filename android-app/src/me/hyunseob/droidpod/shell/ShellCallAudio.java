package me.hyunseob.droidpod.shell;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;

import java.io.FileDescriptor;
import java.io.InterruptedIOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** Cellular audio only. Control stays on the authenticated helper Binder; PCM uses anonymous pipes. */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "MissingPermission"})
public final class ShellCallAudio {

    public static final int AUTO = 0;
    public static final int DIRECT = 1;
    public static final int REDIRECT = 2;

    private static final int CAPTURE_RATE = 16000;
    private static final int PLAY_RATE = 24000;
    private static final int DEVICE_CHECK_MS = 100;
    private static final long ROUTE_TIMEOUT_MS = 700L;
    private static final long DROP_CAPTURE_STALL_MS = 800L;
    private static final long MAX_CAPTURE_STALL_MS = 4_000L;
    private static final long MAX_CAPTURE_SILENCED_MS = 2_000L;
    private static final long MAX_CAPTURE_SILENCE_POLL_GAP_MS = DEVICE_CHECK_MS * 3L;
    private static final long MAX_UPLINK_WRITE_STALL_MS = 1_500L;
    private static final int MAX_FLUSH_BYTES = 256 * 1024;
    private static final int PIPE_CLOSED = OsConstants.POLLERR | OsConstants.POLLHUP | OsConstants.POLLNVAL;

    private final Context context;
    private AudioManager manager;
    private Session active;
    private IBinder lastOwner;
    private Bundle lastStats;

    public ShellCallAudio(Context context) {
        this.context = context;
    }

    private AudioManager manager() throws Exception {
        if (manager == null) {
            manager = AudioManager.class.getConstructor(Context.class).newInstance(context);
        }
        return manager;
    }

    /** Looks at platform contracts and routing topology without opening an audio stream. */
    public Bundle probe(int mode) {
        try {
            if (Process.myUid() != ShellContext.SHELL_UID) {
                throw new IllegalStateException("Call audio must run as Android shell.");
            }
            if (mode < AUTO || mode > REDIRECT) {
                throw new IllegalArgumentException("Unknown cellular audio mode.");
            }
            AudioManager am = manager();
            boolean rx = telephonyDevice(am, AudioManager.GET_DEVICES_INPUTS) != null;
            boolean tx = telephonyDevice(am, AudioManager.GET_DEVICES_OUTPUTS) != null;
            boolean canMute = granted("MODIFY_AUDIO_SETTINGS");
            List<String> directMissing = new ArrayList<>();
            for (String perm : new String[]{"RECORD_AUDIO", "CAPTURE_AUDIO_OUTPUT", "MODIFY_PHONE_STATE"}) {
                if (!granted(perm)) directMissing.add(perm);
            }
            boolean direct = canMute && directMissing.isEmpty() && rx && tx;
            String redirectDetail = null;
            try {
                if (Build.VERSION.SDK_INT < 33) {
                    throw new IllegalStateException("PSTN redirection requires Android 13+.");
                }
                if (!granted("CALL_AUDIO_INTERCEPTION")) {
                    throw new IllegalStateException("Missing CALL_AUDIO_INTERCEPTION.");
                }
                new RedirectApi();
                Object available = AudioManager.class.getMethod("isPstnCallAudioInterceptable").invoke(am);
                if (!Boolean.TRUE.equals(available)) {
                    throw new IllegalStateException("Android audio policy does not expose PSTN interception.");
                }
            } catch (Exception e) {
                redirectDetail = describe(e);
            }
            boolean redirect = canMute && redirectDetail == null;
            boolean ready = !candidates(mode, direct, redirect).isEmpty();
            Bundle out = new Bundle();
            out.putBoolean("ready", ready);
            out.putBoolean("verified", false);
            out.putBoolean("direct", direct);
            out.putBoolean("redirect", redirect);
            out.putBoolean("telephonyRx", rx);
            out.putBoolean("telephonyTx", tx);
            out.putInt("uid", Process.myUid());
            out.putInt("sdk", Build.VERSION.SDK_INT);
            String reason;
            if (ready) {
                reason = "";
            } else if (!canMute) {
                reason = "Missing MODIFY_AUDIO_SETTINGS.";
            } else if (mode == REDIRECT) {
                reason = redirectDetail != null ? redirectDetail : "";
            } else if (mode == DIRECT && !directMissing.isEmpty()) {
                reason = "Missing " + String.join(", ", directMissing) + ".";
            } else if (mode == DIRECT) {
                reason = "Telephony RX/TX devices unavailable.";
            } else {
                String directPart = directMissing.isEmpty()
                        ? "telephony RX/TX unavailable"
                        : "missing " + String.join(", ", directMissing);
                reason = "Direct: " + directPart + "; redirect: " + redirectDetail;
            }
            out.putString("reason", reason);
            return out;
        } catch (Exception e) {
            return failure(describe(e));
        }
    }

    public synchronized Bundle open(int mode, IBinder owner) {
        if (active != null) return failure("A call audio session is already open.");
        if (!owner.isBinderAlive()) return failure("Call audio owner is gone.");
        Bundle capability = probe(mode);
        if (!capability.getBoolean("ready")) return rejected(owner, capability);
        try {
            if (!inPstnCall()) return rejected(owner, failure("Cellular call audio is not active."));
        } catch (Exception e) {
            return rejected(owner, failure(describe(e)));
        }
        List<Integer> modes = candidates(mode, capability.getBoolean("direct"), capability.getBoolean("redirect"));
        List<String> errors = new ArrayList<>(modes.size());
        for (int backend : modes) {
            try {
                return start(backend, owner);
            } catch (Exception e) {
                String route = "";
                if (e instanceof StartFailure) {
                    String r = ((StartFailure) e).route;
                    if (r != null && !r.isEmpty()) route = " [" + r + "]";
                }
                errors.add((backend == DIRECT ? "Direct" : "Redirect") + ": " + describe(e) + route);
            }
            try {
                if (!owner.isBinderAlive() || !inPstnCall()) break;
            } catch (Exception ignored) {
                break;
            }
        }
        return rejected(owner, failure(String.join("; ", errors)));
    }

    private Bundle rejected(IBinder owner, Bundle result) {
        result.putBoolean("active", false);
        result.putBoolean("microphoneRestored", true);
        lastOwner = owner;
        lastStats = new Bundle(result);
        return result;
    }

    private Bundle start(int backend, IBinder owner) throws Exception {
        AudioRecord record = null;
        AudioTrack track = null;
        ParcelFileDescriptor[] fromCall = null;
        ParcelFileDescriptor[] toCall = null;
        Session session = null;
        try {
            if (backend == DIRECT) {
                record = recordBuilder().setAudioSource(MediaRecorder.AudioSource.VOICE_DOWNLINK).build();
                AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                track = trackBuilder(attrs).build();
                AudioDeviceInfo tx = telephonyDevice(manager(), AudioManager.GET_DEVICES_OUTPUTS);
                if (tx == null) throw new IllegalStateException("Telephony uplink device is no longer available.");
                if (!track.setPreferredDevice(tx)) {
                    throw new IllegalStateException("Telephony uplink routing was rejected.");
                }
            } else {
                RedirectApi api = new RedirectApi();
                record = api.record(recordBuilder());
                track = api.track(this::trackBuilder);
            }
            if (record.getState() != AudioRecord.STATE_INITIALIZED) {
                throw new IllegalStateException("Downlink audio could not be initialized.");
            }
            if (record.getAudioSource() != MediaRecorder.AudioSource.VOICE_DOWNLINK) {
                throw new IllegalStateException("The recorder is not using the cellular downlink source.");
            }
            if (track.getState() != AudioTrack.STATE_INITIALIZED) {
                throw new IllegalStateException("Uplink audio could not be initialized.");
            }
            fromCall = ParcelFileDescriptor.createPipe();
            toCall = ParcelFileDescriptor.createPipe();
            nonBlocking(fromCall[1].getFileDescriptor());
            nonBlocking(toCall[0].getFileDescriptor());
            Session created = new Session(owner, backend, record, track, fromCall[1], toCall[0]);
            session = created;
            owner.linkToDeath(created.death, 0);
            if (!inPstnCall() || !owner.isBinderAlive()) {
                throw new IllegalStateException("Cellular call or its owner ended.");
            }
            created.requireCallMicrophoneMute();
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) {
                throw new IllegalStateException("Downlink did not start.");
            }
            track.play();
            if (track.getPlayState() != AudioTrack.PLAYSTATE_PLAYING) {
                throw new IllegalStateException("Uplink did not start.");
            }
            created.establishRoute();
            active = created;
            lastOwner = null;
            lastStats = null;
            created.launch();
            Bundle out = new Bundle();
            out.putBoolean("ready", true);
            out.putBoolean("verified", false);
            out.putString("reason", "");
            out.putInt("mode", backend);
            out.putInt("captureRate", CAPTURE_RATE);
            out.putInt("playRate", PLAY_RATE);
            out.putParcelable("downlink", fromCall[0]);
            out.putParcelable("uplink", toCall[1]);
            return out;
        } catch (Exception e) {
            if (active == session) active = null;
            String route = session != null ? session.route() : routeSummary(record, track);
            if (session != null) {
                session.release();
                lastOwner = owner;
                lastStats = session.snapshot(false, describe(e));
            } else {
                try {
                    if (record != null) record.release();
                } catch (Throwable ignored) {
                }
                try {
                    if (track != null) track.release();
                } catch (Throwable ignored) {
                }
            }
            if (fromCall != null) {
                for (ParcelFileDescriptor pfd : fromCall) {
                    try {
                        pfd.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            if (toCall != null) {
                for (ParcelFileDescriptor pfd : toCall) {
                    try {
                        pfd.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
            throw new StartFailure(describe(e), route, e);
        }
    }

    private static final class StartFailure extends Exception {
        final String route;

        StartFailure(String message, String route, Throwable cause) {
            super(message, cause);
            this.route = route;
        }
    }

    private String routeSummary(AudioRecord record, AudioTrack track) {
        try {
            AudioDeviceInfo rx = record != null ? record.getRoutedDevice() : null;
            AudioDeviceInfo tx = track != null ? track.getRoutedDevice() : null;
            String pstnTx = "";
            if (tx == null || tx.getType() != AudioDeviceInfo.TYPE_TELEPHONY) {
                AudioDeviceInfo tel = telephonyDevice(manager(), AudioManager.GET_DEVICES_OUTPUTS);
                pstnTx = ", telephony tx " + routeDevice(
                        tel != null ? tel.getType() : null,
                        tel != null ? tel.getProductName() : null,
                        tel != null ? tel.getSampleRates() : null);
            }
            return "rx " + routeDevice(
                    rx != null ? rx.getType() : null,
                    rx != null ? rx.getProductName() : null,
                    rx != null ? rx.getSampleRates() : null)
                    + " stream " + (record != null ? record.getSampleRate() : -1) + "Hz, tx "
                    + routeDevice(
                    tx != null ? tx.getType() : null,
                    tx != null ? tx.getProductName() : null,
                    tx != null ? tx.getSampleRates() : null)
                    + " stream " + (track != null ? track.getSampleRate() : -1) + "Hz" + pstnTx;
        } catch (Exception e) {
            return "route unreadable (" + e.getClass().getSimpleName() + ")";
        }
    }

    public synchronized void stop(IBinder owner, String reason) {
        if (active != null && active.owner == owner) finish(active, reason);
    }

    public synchronized void stop(IBinder owner) {
        stop(owner, "Stopped.");
    }

    public synchronized void stopAll() {
        if (active != null) finish(active, "Helper released.");
    }

    public synchronized boolean flush(IBinder owner) {
        Session session = active;
        if (session == null || session.owner != owner) return false;
        try {
            session.flush();
            return true;
        } catch (Exception e) {
            finish(session, "Uplink flush failed: " + describe(e));
            return false;
        }
    }

    public synchronized Bundle stats(IBinder owner) {
        if (active != null && active.owner == owner) {
            return active.snapshot(true, "");
        }
        if (lastOwner == owner && lastStats != null) {
            return new Bundle(lastStats);
        }
        return failure("No call audio session for this owner.");
    }

    private synchronized void finish(Session session, String reason) {
        if (active != session) return;
        session.release();
        lastOwner = session.owner;
        lastStats = session.snapshot(false, reason);
        active = null;
    }

    private static final class RecordingDiagnostics {
        final boolean silenced;
        final int source;
        final int clientRate;
        final int clientChannels;
        final int clientEncoding;
        final int deviceRate;
        final int deviceChannels;
        final int deviceEncoding;

        RecordingDiagnostics(boolean silenced, int source, int clientRate, int clientChannels,
                             int clientEncoding, int deviceRate, int deviceChannels, int deviceEncoding) {
            this.silenced = silenced;
            this.source = source;
            this.clientRate = clientRate;
            this.clientChannels = clientChannels;
            this.clientEncoding = clientEncoding;
            this.deviceRate = deviceRate;
            this.deviceChannels = deviceChannels;
            this.deviceEncoding = deviceEncoding;
        }
    }

    static final class CaptureSilenceDiagnostics {
        private long firstSilencedAtMs = -1L;
        private long lastSilencedAtMs = -1L;
        long maxMs;

        boolean observe(Boolean silenced, long atMs) {
            if (!Boolean.TRUE.equals(silenced)) {
                firstSilencedAtMs = -1L;
                lastSilencedAtMs = -1L;
                return false;
            }
            if (lastSilencedAtMs < 0L || atMs - lastSilencedAtMs < 0L
                    || atMs - lastSilencedAtMs > MAX_CAPTURE_SILENCE_POLL_GAP_MS) {
                firstSilencedAtMs = atMs;
            }
            lastSilencedAtMs = atMs;
            long spanMs = atMs - firstSilencedAtMs;
            maxMs = Math.max(maxMs, spanMs);
            return spanMs >= MAX_CAPTURE_SILENCED_MS;
        }
    }

    static final class PlaybackDiagnostics {
        long writeZeroCount;
        long playbackHeadFrames = -1L;
        long playbackEpoch;
        long playbackEpochDataBytes;
        long playbackPrimeFrames;
        long flushMaxMs;
        private long zeroSinceMs = -1L;
        private long completedZeroMaxMs;
        private long lastWriteMs = -1L;
        private long stoppedAtMs = -1L;

        void recordWrite(int bytes, long atMs) {
            if (bytes == 0) {
                writeZeroCount++;
                if (zeroSinceMs < 0L) zeroSinceMs = atMs;
            } else if (bytes > 0) {
                endZeroStreak(atMs);
                lastWriteMs = atMs;
                playbackEpochDataBytes += bytes;
            }
        }

        void endZeroStreak(long atMs) {
            completedZeroMaxMs = zeroMaxMs(atMs);
            zeroSinceMs = -1L;
        }

        long zeroMaxMs(long nowMs) {
            return Math.max(completedZeroMaxMs, currentZeroStreakMs(nowMs));
        }

        boolean pendingWriteStalled(long nowMs) {
            return stoppedAtMs < 0L && currentZeroStreakMs(nowMs) >= MAX_UPLINK_WRITE_STALL_MS;
        }

        long lastWriteAgeMs(long nowMs) {
            return lastWriteMs < 0L ? -1L : observationTime(nowMs) - lastWriteMs;
        }

        void recordPlaybackHead(int rawFrames) {
            playbackHeadFrames = rawFrames & 0xffff_ffffL;
        }

        void resetPlaybackHead() {
            playbackHeadFrames = -1L;
        }

        void recordTrackFlush() {
            playbackEpoch++;
            playbackEpochDataBytes = 0L;
            playbackPrimeFrames = 0L;
            resetPlaybackHead();
        }

        void recordPrime(int bytes) {
            playbackPrimeFrames += bytes / 2L;
        }

        void recordFlush(long durationMs) {
            flushMaxMs = Math.max(flushMaxMs, durationMs);
        }

        void stop(long atMs) {
            endZeroStreak(atMs);
            stoppedAtMs = atMs;
        }

        private long observationTime(long nowMs) {
            return stoppedAtMs >= 0L ? stoppedAtMs : nowMs;
        }

        private long currentZeroStreakMs(long nowMs) {
            return zeroSinceMs < 0L ? 0L : observationTime(nowMs) - zeroSinceMs;
        }
    }

    private final class Session {
        final IBinder owner;
        private final int backend;
        private final AudioRecord record;
        private final AudioTrack track;
        private final ParcelFileDescriptor down;
        private final ParcelFileDescriptor up;
        private final Object io = new Object();
        private final PlaybackDiagnostics playbackDiagnostics = new PlaybackDiagnostics();
        private final CaptureSilenceDiagnostics captureSilence = new CaptureSilenceDiagnostics();
        private boolean closed;
        private long downBytes;
        private long upBytes;
        private int downPeak;
        private int rxDevice = -1;
        private int txDevice = -1;
        private RecordingDiagnostics recordingDiagnostics;
        private boolean clientSilencedEver;
        private int downSize;
        private int downOffset;
        private int upSize;
        private int upOffset;
        private long downStalledSince;
        private long routeMissingSince;
        private final byte[] downBuffer = new byte[CAPTURE_RATE / 50 * 2];
        private final byte[] upBuffer = new byte[PLAY_RATE / 50 * 2];
        private final StructPollfd checkUp = new StructPollfd();
        private final StructPollfd checkDown = new StructPollfd();
        private final StructPollfd[] descriptors;

        final IBinder.DeathRecipient death = () -> finish(Session.this, "Call audio owner died.");

        Session(IBinder owner, int backend, AudioRecord record, AudioTrack track,
                ParcelFileDescriptor down, ParcelFileDescriptor up) {
            this.owner = owner;
            this.backend = backend;
            this.record = record;
            this.track = track;
            this.down = down;
            this.up = up;
            checkUp.fd = up.getFileDescriptor();
            checkDown.fd = down.getFileDescriptor();
            descriptors = new StructPollfd[]{checkUp, checkDown};
        }

        String route() {
            String extra = "";
            if (recordingDiagnostics != null) {
                extra = ", capture device " + recordingDiagnostics.deviceRate + "Hz/"
                        + recordingDiagnostics.deviceChannels + "ch";
            }
            return routeSummary(record, track) + extra;
        }

        void requireCallMicrophoneMute() throws Exception {
            if (!manager().isMicrophoneMute()) {
                throw new IllegalStateException("Telecom has not muted the handset microphone.");
            }
        }

        void establishRoute() throws Exception {
            primePlayback();
            long deadline = SystemClock.elapsedRealtime() + ROUTE_TIMEOUT_MS;
            do {
                if (!owner.isBinderAlive() || !inPstnCall()) {
                    throw new IllegalStateException("Cellular call or its owner ended.");
                }
                updateRoutes();
                if (txDevice == AudioDeviceInfo.TYPE_TELEPHONY || backend == REDIRECT) return;
                SystemClock.sleep(20);
            } while (SystemClock.elapsedRealtime() < deadline);
            throw new IllegalStateException("Uplink telephony route was not confirmed.");
        }

        private void primePlayback() throws Exception {
            int initialFrames;
            if (Build.VERSION.SDK_INT >= 31) {
                initialFrames = track.setStartThresholdInFrames(
                        Math.max(1, Math.min(PLAY_RATE / 50, track.getBufferSizeInFrames())));
            } else {
                initialFrames = track.getBufferSizeInFrames();
            }
            byte[] silence = new byte[Math.min(Math.max(initialFrames, 1), PLAY_RATE / 4) * 2];
            int accepted = retryPrimeSilence(
                    () -> track.write(silence, 0, silence.length, AudioTrack.WRITE_NON_BLOCKING),
                    () -> SystemClock.sleep(10));
            if (accepted <= 0) {
                throw new IllegalStateException("Uplink track did not accept its initial silence.");
            }
            playbackDiagnostics.recordPrime(accepted);
        }

        private void updateRoutes() {
            AudioDeviceInfo rx = record.getRoutedDevice();
            AudioDeviceInfo tx = track.getRoutedDevice();
            rxDevice = rx != null ? rx.getType() : -1;
            txDevice = tx != null ? tx.getType() : -1;
            RecordingDiagnostics observation = null;
            try {
                Object config = activeRecordingConfiguration(record);
                if (config != null) {
                    boolean silenced = (Boolean) config.getClass().getMethod("isClientSilenced").invoke(config);
                    int source = (Integer) config.getClass().getMethod("getClientAudioSource").invoke(config);
                    Object client = config.getClass().getMethod("getClientFormat").invoke(config);
                    Object device = config.getClass().getMethod("getFormat").invoke(config);
                    observation = new RecordingDiagnostics(
                            silenced,
                            source,
                            (Integer) client.getClass().getMethod("getSampleRate").invoke(client),
                            (Integer) client.getClass().getMethod("getChannelCount").invoke(client),
                            (Integer) client.getClass().getMethod("getEncoding").invoke(client),
                            (Integer) device.getClass().getMethod("getSampleRate").invoke(device),
                            (Integer) device.getClass().getMethod("getChannelCount").invoke(device),
                            (Integer) device.getClass().getMethod("getEncoding").invoke(device));
                }
            } catch (Exception ignored) {
            }
            if (observation != null) {
                recordingDiagnostics = observation;
                clientSilencedEver = clientSilencedEver || observation.silenced;
            }
            boolean captureSilenced = captureSilence.observe(
                    observation != null ? observation.silenced : null,
                    SystemClock.elapsedRealtime());
            if (rxDevice >= 0 && rxDevice != AudioDeviceInfo.TYPE_TELEPHONY) {
                throw new IllegalStateException("Downlink unexpectedly routed to device type " + rxDevice + ".");
            }
            if (txDevice >= 0 && txDevice != AudioDeviceInfo.TYPE_TELEPHONY) {
                throw new IllegalStateException("Uplink unexpectedly routed to device type " + txDevice + ".");
            }
            if (captureSilenced) {
                throw new IllegalStateException("Android silenced the cellular audio capture.");
            }
        }

        void launch() {
            Thread t = new Thread(() -> {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO);
                } catch (Throwable ignored) {
                }
                String reason = "Cellular audio ended.";
                long checkedAt = 0L;
                try {
                    while (true) {
                        long now = SystemClock.elapsedRealtime();
                        boolean[] progressedHolder = new boolean[1];
                        synchronized (io) {
                            if (closed) return;
                            if (now - checkedAt >= DEVICE_CHECK_MS) {
                                if (!inPstnCall()) {
                                    throw new IllegalStateException("Cellular audio mode ended.");
                                }
                                if (!manager().isMicrophoneMute()) {
                                    throw new IllegalStateException("Handset microphone was unmuted.");
                                }
                                updateRoutes();
                                checkedAt = now;
                            }
                            progressedHolder[0] = pump(now);
                        }
                        if (!progressedHolder[0]) SystemClock.sleep(5);
                    }
                } catch (Exception e) {
                    reason = describe(e);
                } finally {
                    finish(Session.this, reason);
                }
            }, "mika-cellular-pcm");
            t.setDaemon(true);
            t.start();
        }

        private boolean pump(long now) throws Exception {
            Os.poll(descriptors, 0);
            for (StructPollfd d : descriptors) {
                if ((d.revents & PIPE_CLOSED) != 0) {
                    throw new IllegalStateException("Call PCM pipe closed.");
                }
            }
            boolean progressed = false;
            if (downOffset == downSize) {
                int count = record.read(downBuffer, 0, downBuffer.length, AudioRecord.READ_NON_BLOCKING);
                if (count < 0) throw new IllegalStateException("Downlink read failed (" + count + ").");
                if (count > 0) {
                    downPeak = Math.max(downPeak, pcmPeak(downBuffer, count));
                    downOffset = 0;
                    downSize = count;
                }
            }
            if (downOffset < downSize) {
                int count = noWouldBlock(() -> Os.write(down.getFileDescriptor(), downBuffer, downOffset, downSize - downOffset));
                downBytes += count;
                downOffset += count;
                if (count > 0) {
                    progressed = true;
                    downStalledSince = 0L;
                } else {
                    if (downStalledSince == 0L) downStalledSince = now;
                    else if (now - downStalledSince >= MAX_CAPTURE_STALL_MS) {
                        throw new IllegalStateException("Downlink consumer stopped draining audio.");
                    } else if (now - downStalledSince >= DROP_CAPTURE_STALL_MS) {
                        // 短暂管道背压时丢弃最旧未写出采样帧继续读取，避免瞬时抖动杀掉整通电话
                        downOffset = downSize;
                    }
                }
            }

            if (!playbackRouteReady()) {
                playbackDiagnostics.endZeroStreak(now);
                if (routeMissingSince == 0L) routeMissingSince = now;
                if (txDevice >= 0 || now - routeMissingSince >= ROUTE_TIMEOUT_MS) {
                    throw new IllegalStateException(
                            "Uplink did not route to the telephony device (actual type " + txDevice + ").");
                }
                return progressed;
            }
            routeMissingSince = 0L;
            if (upSize - upOffset < 2) {
                int tail = upSize - upOffset;
                if (tail == 1) upBuffer[0] = upBuffer[upOffset];
                upOffset = 0;
                int read = noWouldBlock(() -> Os.read(up.getFileDescriptor(), upBuffer, tail, upBuffer.length - tail));
                upSize = tail + read;
            }
            int sampleBytes = (upSize - upOffset) & ~1;
            if (sampleBytes > 0) {
                int count = track.write(upBuffer, upOffset, sampleBytes, AudioTrack.WRITE_NON_BLOCKING);
                if (count < 0) throw new IllegalStateException("Uplink write failed (" + count + ").");
                long writtenAt = SystemClock.elapsedRealtime();
                playbackDiagnostics.recordWrite(count, writtenAt);
                if (playbackDiagnostics.pendingWriteStalled(writtenAt)) {
                    throw new IllegalStateException("Uplink playback stopped accepting audio.");
                }
                upOffset += count;
                upBytes += count;
                progressed = progressed || count > 0;
            }
            return progressed;
        }

        void flush() {
            long started = SystemClock.elapsedRealtime();
            synchronized (io) {
                if (closed) throw new IllegalStateException("closed");
                playbackDiagnostics.endZeroStreak(SystemClock.elapsedRealtime());
                String stage = "drain";
                try {
                    upOffset = 0;
                    upSize = 0;
                    byte[] scratch = new byte[4096];
                    int drained = 0;
                    int n;
                    do {
                        n = noWouldBlock(() -> Os.read(up.getFileDescriptor(), scratch, 0, scratch.length));
                        drained += n;
                        if (drained > MAX_FLUSH_BYTES) {
                            throw new IllegalStateException("Uplink writer kept sending during the interruption.");
                        }
                    } while (n > 0);
                    stage = "pause";
                    track.pause();
                    stage = "flush";
                    track.flush();
                    playbackDiagnostics.recordTrackFlush();
                    txDevice = -1;
                    stage = "play";
                    track.play();
                    stage = "prime";
                    primePlayback();
                } catch (Exception e) {
                    throw new IllegalStateException("stage=" + stage, e);
                } finally {
                    playbackDiagnostics.recordFlush(SystemClock.elapsedRealtime() - started);
                }
            }
        }

        private boolean playbackRouteReady() {
            return backend == REDIRECT || txDevice == AudioDeviceInfo.TYPE_TELEPHONY;
        }

        private boolean samplePlaybackHead() {
            try {
                playbackDiagnostics.recordPlaybackHead(track.getPlaybackHeadPosition());
                return true;
            } catch (Exception ignored) {
                return false;
            }
        }

        Bundle snapshot(boolean alive, String reason) {
            synchronized (io) {
                boolean playbackActive = alive && !closed;
                boolean headFresh = playbackActive && samplePlaybackHead();
                long now = SystemClock.elapsedRealtime();
                Bundle out = new Bundle();
                out.putBoolean("active", alive);
                out.putBoolean("verified", false);
                out.putString("reason", reason);
                out.putInt("mode", backend);
                out.putLong("downBytes", downBytes);
                out.putLong("upBytes", upBytes);
                out.putLong("upWriteZeroCount", playbackDiagnostics.writeZeroCount);
                out.putLong("upWriteZeroMaxMs", playbackDiagnostics.zeroMaxMs(now));
                out.putLong("upLastWriteAgeMs", playbackDiagnostics.lastWriteAgeMs(now));
                out.putLong("upPlaybackHeadFrames", playbackDiagnostics.playbackHeadFrames);
                out.putLong("upPlaybackEpoch", playbackDiagnostics.playbackEpoch);
                out.putLong("upPlaybackEpochDataBytes", playbackDiagnostics.playbackEpochDataBytes);
                out.putLong("upPlaybackPrimeFrames", playbackDiagnostics.playbackPrimeFrames);
                out.putBoolean("upPlaybackHeadFresh", headFresh);
                out.putBoolean("upPlaybackRouteReady", playbackActive && playbackRouteReady());
                out.putLong("upFlushMaxMs", playbackDiagnostics.flushMaxMs);
                out.putInt("downPeak", downPeak);
                out.putInt("rxDevice", rxDevice);
                out.putInt("txDevice", txDevice);
                RecordingDiagnostics config = recordingDiagnostics;
                out.putBoolean("clientSilencedKnown", config != null);
                out.putBoolean("clientSilenced", config != null && config.silenced);
                out.putBoolean("clientSilencedEver", clientSilencedEver);
                out.putLong("clientSilencedMaxMs", captureSilence.maxMs);
                out.putInt("clientSource", config != null ? config.source : -1);
                out.putInt("clientRate", config != null && config.clientRate > 0 ? config.clientRate : -1);
                out.putInt("clientChannels", config != null && config.clientChannels > 0 ? config.clientChannels : -1);
                out.putInt("clientEncoding", config != null && config.clientEncoding > 0 ? config.clientEncoding : -1);
                out.putInt("deviceRate", config != null && config.deviceRate > 0 ? config.deviceRate : -1);
                out.putInt("deviceChannels", config != null && config.deviceChannels > 0 ? config.deviceChannels : -1);
                out.putInt("deviceEncoding", config != null && config.deviceEncoding > 0 ? config.deviceEncoding : -1);
                out.putBoolean("microphoneRestored", !alive);
                return out;
            }
        }

        void release() {
            synchronized (io) {
                if (closed) return;
                playbackDiagnostics.stop(SystemClock.elapsedRealtime());
                samplePlaybackHead();
                closed = true;
                try {
                    owner.unlinkToDeath(death, 0);
                } catch (Throwable ignored) {
                }
                try {
                    down.close();
                } catch (Throwable ignored) {
                }
                try {
                    up.close();
                } catch (Throwable ignored) {
                }
                try {
                    track.pause();
                } catch (Throwable ignored) {
                }
                try {
                    track.flush();
                } catch (Throwable ignored) {
                }
                try {
                    track.release();
                } catch (Throwable ignored) {
                }
                try {
                    record.stop();
                } catch (Throwable ignored) {
                }
                try {
                    record.release();
                } catch (Throwable ignored) {
                }
            }
        }
    }

    private AudioDeviceInfo telephonyDevice(AudioManager am, int direction) {
        for (AudioDeviceInfo d : am.getDevices(direction)) {
            if (d.getType() == AudioDeviceInfo.TYPE_TELEPHONY) return d;
        }
        return null;
    }

    private boolean inPstnCall() throws Exception {
        return manager().getMode() == AudioManager.MODE_IN_CALL;
    }

    private boolean granted(String name) {
        return context.checkSelfPermission("android.permission." + name) == PackageManager.PERMISSION_GRANTED;
    }

    private AudioRecord.Builder recordBuilder() throws Exception {
        AudioRecord.Builder builder = new AudioRecord.Builder();
        if (Build.VERSION.SDK_INT >= 31) builder.setContext(context);
        builder.setAudioFormat(format(CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO));
        int minimum = AudioRecord.getMinBufferSize(
                CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IllegalStateException("16 kHz downlink PCM format is unavailable.");
        builder.setBufferSizeInBytes(Math.max(minimum, CAPTURE_RATE / 10 * 2));
        return builder;
    }

    private AudioTrack.Builder trackBuilder(AudioAttributes attributes) throws Exception {
        AudioTrack.Builder builder = new AudioTrack.Builder();
        if (Build.VERSION.SDK_INT >= 34) builder.setContext(context);
        builder.setAudioAttributes(attributes);
        builder.setAudioFormat(format(PLAY_RATE, AudioFormat.CHANNEL_OUT_MONO));
        builder.setTransferMode(AudioTrack.MODE_STREAM);
        int minimum = AudioTrack.getMinBufferSize(
                PLAY_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IllegalStateException("24 kHz uplink PCM format is unavailable.");
        builder.setBufferSizeInBytes(Math.max(minimum, PLAY_RATE / 20 * 2));
        return builder;
    }

    private static final class RedirectApi {
        private final int pstn;
        private final int usage;
        private final Method systemUsage;
        private final Method capturePreset;
        private final Method recordAttributes;
        private final Method recordMode;
        private final Method trackMode;

        RedirectApi() throws Exception {
            Class<?> integer = int.class;
            pstn = AudioManager.class.getField("CALL_REDIRECT_PSTN").getInt(null);
            usage = AudioAttributes.class.getField("USAGE_CALL_ASSISTANT").getInt(null);
            systemUsage = AudioAttributes.Builder.class.getMethod("setSystemUsage", integer);
            capturePreset = AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", integer);
            recordAttributes = AudioRecord.Builder.class.getMethod("setAudioAttributes", AudioAttributes.class);
            recordMode = AudioRecord.Builder.class.getMethod("setCallRedirectionMode", integer);
            trackMode = AudioTrack.Builder.class.getMethod("setCallRedirectionMode", integer);
        }

        AudioRecord record(AudioRecord.Builder builder) throws Exception {
            AudioAttributes.Builder attr = new AudioAttributes.Builder();
            capturePreset.invoke(attr, MediaRecorder.AudioSource.VOICE_DOWNLINK);
            recordAttributes.invoke(builder, attr.build());
            recordMode.invoke(builder, pstn);
            return builder.build();
        }

        AudioTrack track(TrackBuilderFactory factory) throws Exception {
            AudioAttributes.Builder attr = new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH);
            systemUsage.invoke(attr, usage);
            AudioTrack.Builder playback = factory.create(attr.build());
            trackMode.invoke(playback, pstn);
            return playback.build();
        }
    }

    @FunctionalInterface
    private interface TrackBuilderFactory {
        AudioTrack.Builder create(AudioAttributes attributes) throws Exception;
    }

    @FunctionalInterface
    private interface IoInt {
        /** Os.read / Os.write declare both checked exceptions. */
        int run() throws ErrnoException, InterruptedIOException;
    }

    @FunctionalInterface
    private interface IntSupplier {
        int get();
    }

    static int retryPrimeSilence(IntSupplier write, Runnable pause) {
        for (int i = 0; i < 20; i++) {
            int accepted = write.get();
            if (accepted != 0) return accepted;
            pause.run();
        }
        return write.get();
    }

    static String routeDevice(Integer type, CharSequence name, int[] rates) {
        if (type == null) return "none";
        String label = "";
        if (name != null) {
            String trimmed = name.toString().trim();
            if (trimmed.length() > 32) trimmed = trimmed.substring(0, 32);
            if (!trimmed.isEmpty()) label = " '" + trimmed + "'";
        }
        String supported;
        if (rates != null && rates.length > 0) {
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i < rates.length; i++) {
                if (i > 0) sb.append('/');
                sb.append(rates[i]);
            }
            supported = " " + sb + "Hz";
        } else {
            supported = " any rate";
        }
        return "type " + type + label + supported;
    }

    static List<Integer> candidates(int mode, boolean direct, boolean redirect) {
        switch (mode) {
            case AUTO:
                List<Integer> both = new ArrayList<>(2);
                if (direct) both.add(DIRECT);
                if (redirect) both.add(REDIRECT);
                return both;
            case DIRECT:
                return direct ? Collections.singletonList(DIRECT) : Collections.emptyList();
            case REDIRECT:
                return redirect ? Collections.singletonList(REDIRECT) : Collections.emptyList();
            default:
                return Collections.emptyList();
        }
    }

    private static AudioFormat format(int rate, int mask) {
        return new AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(rate)
                .setChannelMask(mask)
                .build();
    }

    private static void nonBlocking(FileDescriptor fd) throws ErrnoException {
        int flags = Os.fcntlInt(fd, OsConstants.F_GETFL, 0);
        Os.fcntlInt(fd, OsConstants.F_SETFL, flags | OsConstants.O_NONBLOCK);
    }

    /**
     * Non-blocking pipe I/O: treat EAGAIN / EINTR / InterruptedIOException as "no
     * progress this tick" (0), matching Mika. Partial InterruptedIOException
     * transfers still count as progress.
     */
    private static int noWouldBlock(IoInt block) throws ErrnoException {
        try {
            return block.run();
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) return 0;
            throw e;
        } catch (InterruptedIOException e) {
            // Same transient class as EINTR: keep the PCM pump running.
            return Math.max(0, e.bytesTransferred);
        }
    }

    static int pcmPeak(byte[] bytes, int length) {
        int max = 0;
        for (int i = 0; i < length - 1; i += 2) {
            int sample = (bytes[i] & 255) | (bytes[i + 1] << 8);
            max = Math.max(max, Math.abs(sample));
        }
        return max;
    }

    private static Bundle failure(String reason) {
        Bundle out = new Bundle();
        out.putBoolean("ready", false);
        out.putBoolean("verified", false);
        out.putBoolean("active", false);
        out.putString("reason", reason);
        return out;
    }

    private static String describe(Throwable error) {
        Throwable cause = error instanceof InvocationTargetException
                ? ((InvocationTargetException) error).getTargetException()
                : error;
        String msg = cause.getMessage();
        return msg != null ? msg : cause.getClass().getSimpleName();
    }

    private static Object activeRecordingConfiguration(AudioRecord record) throws Exception {
        if (Build.VERSION.SDK_INT >= 35) {
            Method m = AudioRecord.class.getMethod("getActiveRecordingConfiguration");
            return m.invoke(record);
        }
        Method m = AudioRecord.class.getMethod("getActiveRecordingConfigurations");
        @SuppressWarnings("unchecked")
        List<?> list = (List<?>) m.invoke(record);
        return list != null && !list.isEmpty() ? list.get(0) : null;
    }
}