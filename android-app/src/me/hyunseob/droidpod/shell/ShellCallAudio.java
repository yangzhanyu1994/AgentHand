package me.hyunseob.droidpod.shell;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioRecordingConfiguration;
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
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/** Cellular audio only. Control stays on the authenticated helper Binder; PCM uses anonymous pipes. */
@SuppressLint({"PrivateApi", "DiscouragedPrivateApi", "MissingPermission"})
final class ShellCallAudio {
    static final int AUTO = 0;
    static final int DIRECT = 1;
    static final int REDIRECT = 2;

    private static final int CAPTURE_RATE = 16000;
    private static final int PLAY_RATE = 24000;
    private static final int DEVICE_CHECK_MS = 100;
    private static final long ROUTE_TIMEOUT_MS = 700L;
    private static final long MAX_CAPTURE_STALL_MS = 500L;
    private static final long MAX_CAPTURE_SILENCED_MS = 2_000L;
    private static final long MAX_CAPTURE_SILENCE_POLL_GAP_MS = DEVICE_CHECK_MS * 3;
    private static final long MAX_UPLINK_WRITE_STALL_MS = 1_500L;
    private static final int MAX_FLUSH_BYTES = 256 * 1024;

    private static final int PIPE_CLOSED =
            OsConstants.POLLERR | OsConstants.POLLHUP | OsConstants.POLLNVAL;

    private final Context context;
    private AudioManager manager;
    private Session active;
    private IBinder lastOwner;
    private Bundle lastStats;

    ShellCallAudio(Context context) {
        this.context = context;
    }

    private AudioManager manager() {
        if (manager == null) {
            try {
                manager = AudioManager.class.getConstructor(Context.class).newInstance(context);
            } catch (ReflectiveOperationException e) {
                throw new IllegalStateException(e);
            }
        }
        return manager;
    }

    /** Looks at platform contracts and routing topology without opening an audio stream. */
    Bundle probe(int mode) {
        try {
            if (Process.myUid() != ShellContext.SHELL_UID) {
                throw new IllegalStateException("Call audio must run as Android shell.");
            }
            if (mode < AUTO || mode > REDIRECT) {
                throw new IllegalArgumentException("Unknown cellular audio mode.");
            }
            boolean rx = telephonyDevice(AudioManager.GET_DEVICES_INPUTS) != null;
            boolean tx = telephonyDevice(AudioManager.GET_DEVICES_OUTPUTS) != null;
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
                new RedirectApi(); // Resolve hidden methods without opening a stream.
                Object available = AudioManager.class.getMethod("isPstnCallAudioInterceptable")
                        .invoke(manager());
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

    synchronized Bundle open(int mode, IBinder owner) {
        if (active != null) return failure("A call audio session is already open.");
        if (!owner.isBinderAlive()) return failure("Call audio owner is gone.");
        Bundle capability = probe(mode);
        if (!capability.getBoolean("ready")) return rejected(owner, capability);
        if (!inPstnCall()) return rejected(owner, failure("Cellular call audio is not active."));
        List<Integer> modes = candidates(mode, capability.getBoolean("direct"), capability.getBoolean("redirect"));
        List<String> errors = new ArrayList<>(modes.size());
        for (int backend : modes) {
            try {
                return start(backend, owner);
            } catch (Exception e) {
                String route = (e instanceof StartFailure) ? " [" + ((StartFailure) e).route + "]" : "";
                errors.add((backend == DIRECT ? "Direct" : "Redirect") + ": " + describe(e) + route);
            }
            if (!owner.isBinderAlive() || !inPstnCall()) break;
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
                track = trackBuilder(new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()).build();
                AudioDeviceInfo txDev = telephonyDevice(AudioManager.GET_DEVICES_OUTPUTS);
                if (txDev == null) {
                    throw new IllegalStateException("Telephony uplink device is no longer available.");
                }
                if (!track.setPreferredDevice(txDev)) {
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
                if (record != null) try { record.release(); } catch (Throwable ignored) { }
                if (track != null) try { track.release(); } catch (Throwable ignored) { }
            }
            if (fromCall != null) {
                for (ParcelFileDescriptor p : fromCall) if (p != null) try { p.close(); } catch (Throwable ignored) { }
            }
            if (toCall != null) {
                for (ParcelFileDescriptor p : toCall) if (p != null) try { p.close(); } catch (Throwable ignored) { }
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
                AudioDeviceInfo tel = telephonyDevice(AudioManager.GET_DEVICES_OUTPUTS);
                pstnTx = ", telephony tx " + routeDevice(
                        tel != null ? tel.getType() : null,
                        tel != null ? tel.getProductName() : null,
                        tel != null ? tel.getSampleRates() : null);
            }
            int rxRate = record != null ? record.getSampleRate() : -1;
            int txRate = track != null ? track.getSampleRate() : -1;
            return "rx " + routeDevice(
                    rx != null ? rx.getType() : null,
                    rx != null ? rx.getProductName() : null,
                    rx != null ? rx.getSampleRates() : null)
                    + " stream " + rxRate + "Hz, tx "
                    + routeDevice(tx != null ? tx.getType() : null,
                    tx != null ? tx.getProductName() : null,
                    tx != null ? tx.getSampleRates() : null)
                    + " stream " + txRate + "Hz" + pstnTx;
        } catch (Throwable t) {
            return "route unreadable (" + t.getClass().getSimpleName() + ")";
        }
    }

    synchronized void stop(IBinder owner, String reason) {
        if (active != null && active.owner == owner) finish(active, reason);
    }

    synchronized void stopAll() {
        if (active != null) finish(active, "Helper released.");
    }

    synchronized boolean flush(IBinder owner) {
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

    synchronized Bundle stats(IBinder owner) {
        Session session = active;
        if (session != null && session.owner == owner) {
            return session.snapshot(true, "");
        }
        if (lastOwner == owner && lastStats != null) {
            return new Bundle(lastStats);
        }
        return failure("No call audio session for this owner.");
    }

    synchronized void finish(Session session, String reason) {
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

        RecordingDiagnostics(boolean silenced, int source, int clientRate, int clientChannels, int clientEncoding,
                             int deviceRate, int deviceChannels, int deviceEncoding) {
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
        private long maxMs;
        private long firstSilencedAtMs = -1L;
        private long lastSilencedAtMs = -1L;

        long getMaxMs() {
            return maxMs;
        }

        boolean observe(Boolean silenced, long atMs) {
            if (silenced == null || !silenced) {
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
        private long writeZeroCount;
        private long playbackHeadFrames = -1L;
        private long playbackEpoch;
        private long playbackEpochDataBytes;
        private long playbackPrimeFrames;
        private long flushMaxMs;
        private long zeroSinceMs = -1L;
        private long completedZeroMaxMs;
        private long lastWriteMs = -1L;
        private long stoppedAtMs = -1L;

        long getWriteZeroCount() { return writeZeroCount; }
        long getPlaybackHeadFrames() { return playbackHeadFrames; }
        long getPlaybackEpoch() { return playbackEpoch; }
        long getPlaybackEpochDataBytes() { return playbackEpochDataBytes; }
        long getPlaybackPrimeFrames() { return playbackPrimeFrames; }
        long getFlushMaxMs() { return flushMaxMs; }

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
            String extra = recordingDiagnostics != null
                    ? ", capture device " + recordingDiagnostics.deviceRate + "Hz/"
                    + recordingDiagnostics.deviceChannels + "ch"
                    : "";
            return routeSummary(record, track) + extra;
        }

        void requireCallMicrophoneMute() {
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
                        Math.max(Math.min(PLAY_RATE / 50, track.getBufferSizeInFrames()), 1));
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

        private void updateRoutes() throws Exception {
            AudioDeviceInfo rx = record.getRoutedDevice();
            rxDevice = rx != null ? rx.getType() : -1;
            AudioDeviceInfo tx = track.getRoutedDevice();
            txDevice = tx != null ? tx.getType() : -1;
            RecordingDiagnostics observation = null;
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    AudioRecordingConfiguration config = record.getActiveRecordingConfiguration();
                    if (config != null) {
                        AudioFormat client = config.getClientFormat();
                        AudioFormat device = config.getFormat();
                        boolean silenced = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && config.isClientSilenced();
                        observation = new RecordingDiagnostics(
                                silenced,
                                config.getClientAudioSource(),
                                client.getSampleRate(),
                                client.getChannelCount(),
                                client.getEncoding(),
                                device.getSampleRate(),
                                device.getChannelCount(),
                                device.getEncoding());
                    }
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
                                if (!inPstnCall()) throw new IllegalStateException("Cellular audio mode ended.");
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
            }, "droidpod-cellular-pcm");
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
                int count = noWouldBlock(() ->
                        Os.write(down.getFileDescriptor(), downBuffer, downOffset, downSize - downOffset));
                downBytes += count;
                downOffset += count;
                if (count > 0) {
                    progressed = true;
                    downStalledSince = 0L;
                } else {
                    if (downStalledSince == 0L) downStalledSince = now;
                    else if (now - downStalledSince >= MAX_CAPTURE_STALL_MS) {
                        throw new IllegalStateException("Downlink consumer stopped draining audio.");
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
                upSize = tail + noWouldBlock(() ->
                        Os.read(up.getFileDescriptor(), upBuffer, tail, upBuffer.length - tail));
            }
            int sampleBytes = (upSize - upOffset) & -2;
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
                if (count > 0) progressed = true;
            }
            return progressed;
        }

        void flush() throws Exception {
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
                Bundle b = new Bundle();
                b.putBoolean("active", alive);
                b.putBoolean("verified", false);
                b.putString("reason", reason);
                b.putInt("mode", backend);
                b.putLong("downBytes", downBytes);
                b.putLong("upBytes", upBytes);
                b.putLong("upWriteZeroCount", playbackDiagnostics.getWriteZeroCount());
                b.putLong("upWriteZeroMaxMs", playbackDiagnostics.zeroMaxMs(now));
                b.putLong("upLastWriteAgeMs", playbackDiagnostics.lastWriteAgeMs(now));
                b.putLong("upPlaybackHeadFrames", playbackDiagnostics.getPlaybackHeadFrames());
                b.putLong("upPlaybackEpoch", playbackDiagnostics.getPlaybackEpoch());
                b.putLong("upPlaybackEpochDataBytes", playbackDiagnostics.getPlaybackEpochDataBytes());
                b.putLong("upPlaybackPrimeFrames", playbackDiagnostics.getPlaybackPrimeFrames());
                b.putBoolean("upPlaybackHeadFresh", headFresh);
                b.putBoolean("upPlaybackRouteReady", playbackActive && playbackRouteReady());
                b.putLong("upFlushMaxMs", playbackDiagnostics.getFlushMaxMs());
                b.putInt("downPeak", downPeak);
                b.putInt("rxDevice", rxDevice);
                b.putInt("txDevice", txDevice);
                RecordingDiagnostics config = recordingDiagnostics;
                b.putBoolean("clientSilencedKnown", config != null);
                b.putBoolean("clientSilenced", config != null && config.silenced);
                b.putBoolean("clientSilencedEver", clientSilencedEver);
                b.putLong("clientSilencedMaxMs", captureSilence.getMaxMs());
                b.putInt("clientSource", config != null ? config.source : -1);
                b.putInt("clientRate", config != null && config.clientRate > 0 ? config.clientRate : -1);
                b.putInt("clientChannels", config != null && config.clientChannels > 0 ? config.clientChannels : -1);
                b.putInt("clientEncoding", config != null && config.clientEncoding > 0 ? config.clientEncoding : -1);
                b.putInt("deviceRate", config != null && config.deviceRate > 0 ? config.deviceRate : -1);
                b.putInt("deviceChannels", config != null && config.deviceChannels > 0 ? config.deviceChannels : -1);
                b.putInt("deviceEncoding", config != null && config.deviceEncoding > 0 ? config.deviceEncoding : -1);
                b.putBoolean("microphoneRestored", !alive);
                return b;
            }
        }

        void release() {
            synchronized (io) {
                if (closed) return;
                playbackDiagnostics.stop(SystemClock.elapsedRealtime());
                samplePlaybackHead();
                closed = true;
                try { owner.unlinkToDeath(death, 0); } catch (Throwable ignored) { }
                try { down.close(); } catch (Throwable ignored) { }
                try { up.close(); } catch (Throwable ignored) { }
                try { track.pause(); } catch (Throwable ignored) { }
                try { track.flush(); } catch (Throwable ignored) { }
                try { track.release(); } catch (Throwable ignored) { }
                try { record.stop(); } catch (Throwable ignored) { }
                try { record.release(); } catch (Throwable ignored) { }
            }
        }
    }

    private interface IntSupplier {
        int get() throws ErrnoException;
    }

    private AudioDeviceInfo telephonyDevice(int direction) {
        for (AudioDeviceInfo d : manager().getDevices(direction)) {
            if (d.getType() == AudioDeviceInfo.TYPE_TELEPHONY) return d;
        }
        return null;
    }

    private boolean inPstnCall() {
        return manager().getMode() == AudioManager.MODE_IN_CALL;
    }

    private boolean granted(String name) {
        return context.checkSelfPermission("android.permission." + name) == PackageManager.PERMISSION_GRANTED;
    }

    private AudioRecord.Builder recordBuilder() {
        AudioRecord.Builder b = new AudioRecord.Builder();
        if (Build.VERSION.SDK_INT >= 31) b.setContext(context);
        b.setAudioFormat(format(CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO));
        int minimum = AudioRecord.getMinBufferSize(
                CAPTURE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IllegalStateException("16 kHz downlink PCM format is unavailable.");
        b.setBufferSizeInBytes(Math.max(minimum, CAPTURE_RATE / 10 * 2));
        return b;
    }

    private AudioTrack.Builder trackBuilder(AudioAttributes attributes) {
        AudioTrack.Builder b = new AudioTrack.Builder();
        if (Build.VERSION.SDK_INT >= 34) b.setContext(context);
        b.setAudioAttributes(attributes);
        b.setAudioFormat(format(PLAY_RATE, AudioFormat.CHANNEL_OUT_MONO));
        b.setTransferMode(AudioTrack.MODE_STREAM);
        int minimum = AudioTrack.getMinBufferSize(
                PLAY_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        if (minimum <= 0) throw new IllegalStateException("24 kHz uplink PCM format is unavailable.");
        b.setBufferSizeInBytes(Math.max(minimum, PLAY_RATE / 20 * 2));
        return b;
    }

    private static final class RedirectApi {
        private final Class<?> integer = int.class;
        private final int pstn;
        private final int usage;
        private final Method systemUsage;
        private final Method capturePreset;
        private final Method recordAttributes;
        private final Method recordMode;
        private final Method trackMode;

        @SuppressLint("PrivateApi")
        RedirectApi() throws ReflectiveOperationException {
            pstn = AudioManager.class.getField("CALL_REDIRECT_PSTN").getInt(null);
            usage = AudioAttributes.class.getField("USAGE_CALL_ASSISTANT").getInt(null);
            systemUsage = AudioAttributes.Builder.class.getMethod("setSystemUsage", integer);
            capturePreset = AudioAttributes.Builder.class.getMethod("setInternalCapturePreset", integer);
            recordAttributes = AudioRecord.Builder.class.getMethod("setAudioAttributes", AudioAttributes.class);
            recordMode = AudioRecord.Builder.class.getMethod("setCallRedirectionMode", integer);
            trackMode = AudioTrack.Builder.class.getMethod("setCallRedirectionMode", integer);
        }

        AudioRecord record(AudioRecord.Builder builder) throws ReflectiveOperationException {
            AudioAttributes.Builder attr = new AudioAttributes.Builder();
            capturePreset.invoke(attr, MediaRecorder.AudioSource.VOICE_DOWNLINK);
            recordAttributes.invoke(builder, attr.build());
            recordMode.invoke(builder, pstn);
            return builder.build();
        }

        AudioTrack track(TrackBuilderFactory builderFactory) throws ReflectiveOperationException {
            AudioAttributes.Builder attr = new AudioAttributes.Builder()
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH);
            systemUsage.invoke(attr, usage);
            AudioTrack.Builder playback = builderFactory.build(attr.build());
            trackMode.invoke(playback, pstn);
            return playback.build();
        }
    }

    private interface TrackBuilderFactory {
        AudioTrack.Builder build(AudioAttributes attributes);
    }

    static int retryPrimeSilence(WriteFn write, Runnable pause) {
        for (int i = 0; i < 20; i++) {
            int accepted = write.write();
            if (accepted != 0) return accepted;
            pause.run();
        }
        return write.write();
    }

    interface WriteFn {
        int write();
    }

    static String routeDevice(Integer type, CharSequence name, int[] rates) {
        if (type == null) return "none";
        String label = "";
        if (name != null) {
            String trimmed = name.toString().trim();
            if (!trimmed.isEmpty()) {
                label = " '" + (trimmed.length() > 32 ? trimmed.substring(0, 32) : trimmed) + "'";
            }
        }
        String supported = "";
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
        List<Integer> out = new ArrayList<>();
        switch (mode) {
            case AUTO:
                if (direct) out.add(DIRECT);
                if (redirect) out.add(REDIRECT);
                break;
            case DIRECT:
                if (direct) out.add(DIRECT);
                break;
            case REDIRECT:
                if (redirect) out.add(REDIRECT);
                break;
            default:
                break;
        }
        return out;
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

    private static int noWouldBlock(IntSupplier block) throws ErrnoException {
        try {
            return block.get();
        } catch (ErrnoException e) {
            if (e.errno == OsConstants.EAGAIN || e.errno == OsConstants.EINTR) return 0;
            throw e;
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
        Bundle b = new Bundle();
        b.putBoolean("ready", false);
        b.putBoolean("verified", false);
        b.putBoolean("active", false);
        b.putString("reason", reason);
        return b;
    }

    private static String describe(Throwable error) {
        Throwable cause = error instanceof InvocationTargetException
                ? ((InvocationTargetException) error).getTargetException()
                : error;
        String msg = cause.getMessage();
        return msg != null ? msg : cause.getClass().getSimpleName();
    }

}