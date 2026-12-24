package me.hyunseob.droidpod.calls;

import android.Manifest;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.telecom.Call;
import android.telecom.PhoneAccountHandle;
import android.telecom.TelecomManager;
import android.telecom.VideoProfile;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.hyunseob.droidpod.Webhooks;
import me.hyunseob.droidpod.shell.ShellBridge;
import me.hyunseob.droidpod.shell.ShellCallAudio;
import me.hyunseob.droidpod.shell.ShellManager;
import org.json.JSONArray;
import org.json.JSONObject;

/** Owns one AI call attempt at a time; default dialer keeps carrier call UI. */
public final class CallManager {
    private static final String TAG = "DroidPodCall";
    private static volatile CallManager instance;

    public static CallManager get(Context ctx) {
        if (instance == null) {
            synchronized (CallManager.class) {
                if (instance == null) instance = new CallManager(ctx.getApplicationContext());
            }
        }
        return instance;
    }

    public static boolean canReleaseTelecomMute(boolean attached, int state, java.util.List<Integer> otherStates) {
        if (!attached || (state != Call.STATE_ACTIVE && state != Call.STATE_HOLDING)) return false;
        for (int s : otherStates) {
            if (s != Call.STATE_RINGING && s != Call.STATE_DISCONNECTED) return false;
        }
        return true;
    }

    /** 根据通话状态与系统方向标识判断是否为来电（纯逻辑便于单测）。 */
    public static boolean isIncomingDirection(int state, int callDirection) {
        return state == Call.STATE_RINGING || callDirection == Call.Details.DIRECTION_INCOMING;
    }

    private static boolean isIncomingCall(Call call) {
        if (call == null) return false;
        int dir = Call.Details.DIRECTION_UNKNOWN;
        if (Build.VERSION.SDK_INT >= 29 && call.getDetails() != null) {
            dir = call.getDetails().getCallDirection();
        }
        return isIncomingDirection(call.getState(), dir);
    }

    private final Context app;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService io = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-call-io");
        t.setDaemon(true);
        return t;
    });
    private final CallSettings settings;
    private final CallCredentialStore credentials;
    private final CallHistory history;
    private final ScheduledDialStore tasks;
    private final IncomingTaskStore incomingTasks;
    private final CallTelecomAccess access;
    private final Map<Call, Tracked> tracked = new LinkedHashMap<>();
    private final Object dialTaskLock = new Object();
    private AiSession aiSession;
    private volatile boolean aiStarting;
    private String detail;
    private volatile Tracked pendingOutgoing;
    private volatile long pendingOutgoingAt;

    private CallManager(Context app) {
        this.app = app;
        this.settings = new CallSettings(app);
        this.credentials = new CallCredentialStore(app);
        this.history = new CallHistory(app);
        this.tasks = new ScheduledDialStore(app);
        this.incomingTasks = new IncomingTaskStore(app);
        this.access = new CallTelecomAccess(app);
    }

    public static final class UiSnapshot {
        public final boolean enabled;
        public final AnswerMode answerMode;
        public final boolean phonePermissions;
        public final boolean companionSupported;
        public final boolean companionReady;
        public final boolean shellConnected;
        public final boolean audioVerified;
        public final boolean credentialsConfigured;
        public final boolean aiActive;
        public final String activePhase;
        public final String activeCaller;
        public final String detail;
        public final int ringTimeoutSec;
        public final long lastCallEndedAt;
        public final int lastCallDurationSec;

        UiSnapshot(boolean enabled, AnswerMode answerMode, boolean phonePermissions,
                   boolean companionSupported, boolean companionReady, boolean shellConnected,
                   boolean audioVerified, boolean credentialsConfigured, boolean aiActive,
                   String activePhase, String activeCaller, String detail,
                   int ringTimeoutSec, long lastCallEndedAt, int lastCallDurationSec) {
            this.enabled = enabled;
            this.answerMode = answerMode;
            this.phonePermissions = phonePermissions;
            this.companionSupported = companionSupported;
            this.companionReady = companionReady;
            this.shellConnected = shellConnected;
            this.audioVerified = audioVerified;
            this.credentialsConfigured = credentialsConfigured;
            this.aiActive = aiActive;
            this.activePhase = activePhase != null ? activePhase : "";
            this.activeCaller = activeCaller != null ? activeCaller : "";
            this.detail = detail != null ? detail : "";
            this.ringTimeoutSec = ringTimeoutSec;
            this.lastCallEndedAt = lastCallEndedAt;
            this.lastCallDurationSec = lastCallDurationSec;
        }
    }

    public interface CredentialTestCallback {
        void onResult(boolean ok, String kind, Long code, long elapsedMs);
    }

    /** 主线程安全的无阻塞状态快照，供主页仪表板与设置界面刷新。 */
    public UiSnapshot uiSnapshot() {
        Tracked active = activeTracked();
        String phase = "";
        String caller = "";
        if (active != null) {
            phase = active.call == null ? "dialing" : phaseName(active.call.getState());
            caller = (active.name != null && !active.name.isEmpty()) ? active.name
                    : (active.number != null ? active.number : "");
        }
        long lastEnded = 0L;
        int lastDur = 0;
        java.util.List<CallHistory.Entry> recent = history.recent(1);
        if (!recent.isEmpty()) {
            CallHistory.Entry last = recent.get(0);
            lastEnded = last.endedAt > 0L ? last.endedAt : last.startedAt;
            lastDur = last.durationSec;
        }
        return new UiSnapshot(
                settings.enabled(),
                settings.answerMode(),
                access.hasPhonePermissions(),
                access.supported(),
                access.ready(),
                ShellManager.get().bridge() != null,
                settings.audioVerified(),
                credentials.configured(),
                aiSession != null,
                phase,
                caller,
                detail,
                settings.ringTimeoutSeconds(),
                lastEnded,
                lastDur);
    }

    public void onShellReady() {
        refreshReadiness(null);
    }

    /** 在后台线程重新核验电话伴侣模式与音频通路，完成后回到主线程通知界面刷新。 */
    public void refreshReadiness(Runnable onDone) {
        io.execute(() -> {
            if (!settings.enabled()) {
                detail = null;
            } else {
                ShellBridge bridge = ShellManager.get().bridge();
                if (bridge == null) {
                    settings.setAudioVerified(false);
                    detail = "shizuku_not_connected";
                } else if (!access.supported()) {
                    detail = "companion_unsupported";
                } else if (!access.hasPhonePermissions()) {
                    detail = "phone_permission_missing";
                } else {
                    String err = access.prepare(bridge);
                    detail = err;
                    probeAudio(bridge);
                    if (err == null && settings.audioVerified()) {
                        detail = null;
                    }
                }
            }
            if (onDone != null) main.post(onDone);
        });
    }

    /** 在线验证火山实时语音凭据：完成 session.created 握手后立即断开，绝不记录凭据明文。 */
    public void testVolcCredentials(String inputApiKey, String inputAppId, String inputAccessKey,
                                    CredentialTestCallback cb) {
        String apiKey = inputApiKey == null ? "" : inputApiKey.trim();
        String appId = inputAppId == null ? "" : inputAppId.trim();
        String accessKey = inputAccessKey == null ? "" : inputAccessKey.trim();
        Thread t = new Thread(() -> {
            VolcRealtimeCredentials cred;
            if (!apiKey.isEmpty() || (!appId.isEmpty() && !accessKey.isEmpty())) {
                cred = new VolcRealtimeCredentials(apiKey, appId, accessKey);
            } else {
                try {
                    cred = credentials.load();
                } catch (Exception e) {
                    main.post(() -> cb.onResult(false, "load_failed", null, 0L));
                    return;
                }
            }
            if (!cred.valid()) {
                main.post(() -> cb.onResult(false, "not_configured", null, 0L));
                return;
            }
            long start = SystemClock.elapsedRealtime();
            VolcRealtimeSession session = new VolcRealtimeSession(
                    "连接测试", settings.speaker(),
                    new VolcRealtimeSession.EventListener() {
                        @Override public void onUserSpeaking() { }
                        @Override public void onUserTranscript(String text, boolean isFinal) { }
                        @Override public void onAssistantAudio(byte[] pcm) { }
                        @Override public void onAssistantText(String delta) { }
                        @Override public void onError(VolcRealtimeSession.RealtimeError error) { }
                        @Override public void onClosed() { }
                    });
            try {
                session.connect(cred, 10_000);
                long elapsed = SystemClock.elapsedRealtime() - start;
                main.post(() -> cb.onResult(true, "ok", null, elapsed));
            } catch (VolcRealtimeSession.RealtimeError e) {
                long elapsed = SystemClock.elapsedRealtime() - start;
                String kind = e.kind.name().toLowerCase(java.util.Locale.ROOT);
                Long code = e.code;
                main.post(() -> cb.onResult(false, kind, code, elapsed));
            } catch (Exception e) {
                long elapsed = SystemClock.elapsedRealtime() - start;
                main.post(() -> cb.onResult(false, "network", null, elapsed));
            } finally {
                session.close();
            }
        }, "droidpod-volc-test");
        t.setDaemon(true);
        t.start();
    }

    private void probeAudio(ShellBridge bridge) {
        try {
            Bundle probe = bridge.probeCallAudio(settings.audioModeWire());
            if (probe != null && probe.getBoolean("old_helper", false)) {
                ShellManager.get().rebindShizukuUserServiceIfNeeded(app);
                settings.setAudioVerified(false);
                detail = "old_shell_helper_rebinding";
                return;
            }
            boolean ready = probe != null && probe.getBoolean("ready", false);
            settings.setAudioVerified(ready);
            if (!ready) detail = probe != null ? probe.getString("reason", "") : "probe_null";
        } catch (Exception e) {
            settings.setAudioVerified(false);
        }
    }

    private static boolean numbersMatchForBinding(String pendingNum, String actualNum) {
        if (actualNum == null || actualNum.trim().isEmpty()) return false;
        if (pendingNum == null || pendingNum.trim().isEmpty()) return false;
        String k1 = CallPolicy.incomingMatchKey(pendingNum);
        String k2 = CallPolicy.incomingMatchKey(actualNum);
        if (k1 != null && k2 != null) return k1.equals(k2);
        return pendingNum.trim().equals(actualNum.trim());
    }

    private static boolean samePhoneNumber(String a, String b) {
        String sa = a == null ? "" : a.trim();
        String sb = b == null ? "" : b.trim();
        if (sa.isEmpty() && sb.isEmpty()) return true;
        if (sa.isEmpty() || sb.isEmpty()) return false;
        String k1 = CallPolicy.incomingMatchKey(sa);
        String k2 = CallPolicy.incomingMatchKey(sb);
        if (k1 != null && k2 != null) return k1.equals(k2);
        return sa.equals(sb);
    }

    /** 仅当方向为外呼、未断开、未超时且实际号码与待绑定外呼号码匹配时，才确认归属并消费 pendingOutgoing。 */
    private Tracked tryBindPendingOutgoing(Call call, String actualNum) {
        if (call == null || actualNum == null || actualNum.trim().isEmpty()) return null;
        if (isIncomingCall(call) || call.getState() == Call.STATE_DISCONNECTED) return null;
        synchronized (this) {
            if (pendingOutgoing != null && SystemClock.elapsedRealtime() - pendingOutgoingAt > 30_000L) {
                pendingOutgoing = null;
            }
            if (pendingOutgoing != null && numbersMatchForBinding(pendingOutgoing.number, actualNum)) {
                Tracked bound = pendingOutgoing;
                pendingOutgoing = null;
                return bound;
            }
        }
        return null;
    }

    private boolean canStartAiFor(Tracked t, Call call) {
        if (t == null || call == null) return false;
        if (tracked.get(call) != t) return false;
        if (t.finished || t.takeover) return false;
        if (t.aiStartedAtMs > 0L) return false;
        if (t.endReason != null && !t.endReason.isEmpty()) return false;
        if (call.getState() != Call.STATE_ACTIVE) return false;
        if (t.answeredByAi) return true;
        if (t.outgoing) {
            String actualNum = number(call);
            String targetNum = (t.expectedNumber != null && !t.expectedNumber.isEmpty()) ? t.expectedNumber : t.number;
            return numbersMatchForBinding(targetNum, actualNum);
        }
        return false;
    }

    public void onCallAdded(PhoneInCallService svc, Call call) {
        String actualNum = number(call);
        // 缺号通话保持未确认状态，绝不提前消费 pendingOutgoing；待号码明确匹配后再绑定归属
        Tracked t = tryBindPendingOutgoing(call, actualNum);
        if (t == null) {
            t = new Tracked(call);
        }
        t.attach(call);
        String dn = PhoneContacts.displayName(app, t.number);
        if (dn != null && !dn.isEmpty()) t.name = dn;
        else if (t.name == null) t.name = "";
        tracked.put(call, t);
        maybeScheduleAutoAnswer(svc, t);
    }

    public void onCallChanged(PhoneInCallService svc, Call call) {
        Tracked t = tracked.get(call);
        if (t == null) return;
        int state = call.getState();
        String actualNum = number(call);
        if (!t.finished && state != Call.STATE_DISCONNECTED) {
            if (!t.outgoing && !t.answeredByAi && !t.takeover && actualNum != null && !actualNum.isEmpty()) {
                Tracked bound = tryBindPendingOutgoing(call, actualNum);
                if (bound != null) {
                    bound.attach(call);
                    String dn = PhoneContacts.displayName(app, bound.number);
                    if (dn != null && !dn.isEmpty()) bound.name = dn;
                    else if (bound.name == null) bound.name = "";
                    tracked.put(call, bound);
                    t = bound;
                }
            } else if (t.outgoing && !t.answeredByAi && actualNum != null && !actualNum.isEmpty()) {
                String targetNum = (t.expectedNumber != null && !t.expectedNumber.isEmpty()) ? t.expectedNumber : t.number;
                if (!numbersMatchForBinding(targetNum, actualNum) && t.aiStartedAtMs == 0L && !aiStarting) {
                    // 外呼通话在 AI 启动前号码变更为其他号码：剥离原任务目标与开场白，防止无关通话继承指令
                    t.outgoing = false;
                    t.aiPlanned = false;
                    t.goal = null;
                    t.customOpening = null;
                    t.taskKind = "";
                    t.expectedNumber = null;
                    t.number = actualNum;
                    String dn = PhoneContacts.displayName(app, actualNum);
                    t.name = dn != null ? dn : "";
                }
            }
            t.attach(call);
            if ((t.name == null || t.name.isEmpty()) && t.number != null && !t.number.isEmpty()) {
                String dn = PhoneContacts.displayName(app, t.number);
                if (dn != null && !dn.isEmpty()) t.name = dn;
            }
        }
        if (state == Call.STATE_RINGING) {
            maybeScheduleAutoAnswer(svc, t);
        } else if (state == Call.STATE_ACTIVE && aiSession == null && canStartAiFor(t, call)) {
            startAi(svc, t, t.answeredByAi);
        } else if (state == Call.STATE_ACTIVE && !t.answeredByAi && !t.outgoing) {
            // 机主在 AI 代接前手动接听：立刻取消自动代接定时器并释放预连的火山会话
            main.removeCallbacks(t.timeoutRunnable);
            final VolcRealtimeSession pre = t.pendingSession;
            t.pendingSession = null;
            if (pre != null) {
                io.execute(() -> {
                    try { pre.close(); } catch (Exception ignored) { }
                });
            }
        } else if (state == Call.STATE_DISCONNECTED) {
            finishTracked(t, "disconnected");
        }
    }

    public void onCallRemoved(PhoneInCallService svc, Call call) {
        Tracked t = tracked.remove(call);
        if (t != null) finishTracked(t, "removed");
    }

    public void onTelecomMuteChanged(PhoneInCallService svc, boolean muted) {
        if (aiSession != null && aiSession.muteLease != null && aiSession.muteLease.observeTelecomMute(muted)) {
            stopAi("user_takeover");
        }
    }

    private void maybeScheduleAutoAnswer(PhoneInCallService svc, Tracked t) {
        if (!settings.enabled() || !credentials.configured() || !settings.audioVerified()) return;
        Call call = t.call;
        if (call == null || call.getState() != Call.STATE_RINGING) return;
        if (call.getState() != Call.STATE_RINGING) return;
        String number = number(call);
        ContactLookup contacts = PhoneContacts.lookup(app);
        long ringMs = SystemClock.elapsedRealtime() - t.ringingSince;
        CallPolicy.IncomingTaskRule matchedTask = CallPolicy.matchIncomingTask(incomingTasks.list(), number);
        CallPolicy.IncomingAiPlan plan;
        if (matchedTask != null) {
            t.matchedTaskId = matchedTask.id;
            t.matchedTaskOneShot = matchedTask.oneShot;
            t.goal = matchedTask.instruction;
            if (!matchedTask.opening.isEmpty()) t.customOpening = matchedTask.opening;
            if (CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE.equals(matchedTask.triggerMode)) {
                plan = CallPolicy.IncomingAiPlan.IMMEDIATE;
            } else {
                long need = CallPolicy.ringTimeoutMs(settings.ringTimeoutSeconds());
                if (ringMs >= need && ringMs <= CallPolicy.AUTO_ANSWER_WINDOW_MS) {
                    plan = CallPolicy.IncomingAiPlan.IMMEDIATE;
                } else if (ringMs < need) {
                    plan = CallPolicy.IncomingAiPlan.AFTER_RING_TIMEOUT;
                } else {
                    plan = CallPolicy.IncomingAiPlan.NEVER;
                }
            }
        } else {
            plan = CallPolicy.incomingAiPlan(
                    settings.answerMode(), number, credentials.configured(), settings.audioVerified(),
                    settings.allowHiddenNumbers(), settings.selectedNumbers(), settings.ringTimeoutSeconds(),
                    ringMs, contacts);
        }
        t.aiPlanned = plan != CallPolicy.IncomingAiPlan.NEVER;
        if (plan == CallPolicy.IncomingAiPlan.IMMEDIATE
                && CallPolicy.shouldAnswerNow(plan, ringMs, settings.ringTimeoutSeconds())) {
            attemptAnswer(svc, t);
        } else if (plan == CallPolicy.IncomingAiPlan.AFTER_RING_TIMEOUT) {
            long delay = CallPolicy.ringTimeoutMs(settings.ringTimeoutSeconds()) - ringMs;
            if (delay < 0) delay = 0;
            main.removeCallbacks(t.timeoutRunnable);
            t.timeoutRunnable = () -> {
                if (call.getState() == Call.STATE_RINGING) attemptAnswer(svc, t);
            };
            main.postDelayed(t.timeoutRunnable, delay);
        }
    }

    private void attemptAnswer(PhoneInCallService svc, Tracked t) {
        if (t.answering || t.answeredByAi) return;
        t.answering = true;
        io.execute(() -> {
            if (!preconnectVolc(t, true)) {
                t.answering = false;
                detail = "volc_unavailable";
                return;
            }
            main.post(() -> {
                try {
                    t.call.answer(VideoProfile.STATE_AUDIO_ONLY);
                    t.answeredByAi = true;
                    // 仅在系统已切入 ACTIVE 时立即启动 AI；若仍为 RINGING 则交由 onCallChanged 接管，避免 requestMute 必败
                    if (t.call.getState() == Call.STATE_ACTIVE) {
                        startAi(svc, t, true);
                    }
                } catch (Throwable e) {
                    t.answering = false;
                    failAiStart(svc, t, "answer_failed");
                }
            });
        });
    }

    private boolean preconnectVolc(Tracked t, boolean incoming) {
        try {
            VolcRealtimeCredentials cred = credentials.load();
            if (!cred.valid()) return false;
            String prompt = incoming
                    ? CallPolicy.systemPrompt(settings.persona(), false, null, settings.replyRules(), t.goal)
                    : CallPolicy.systemPrompt(settings.persona(), true, t.goal, null, null);
            VolcRealtimeSession session = new VolcRealtimeSession(prompt, settings.speaker(),
                    new VolcRealtimeSession.EventListener() {
                        @Override public void onUserSpeaking() {
                            t.userHasSpoken = true;
                            t.lastActivityAtMs = SystemClock.elapsedRealtime();
                            AiSession s = aiSession;
                            if (s != null) {
                                if (s.bridge_pcm != null) {
                                    s.bridge_pcm.clearAssistantPlaybackQueue();
                                }
                                if (s.bridge != null) {
                                    io.execute(() -> {
                                        try {
                                            s.bridge.flushCallAudio(s.owner);
                                        } catch (Exception ignored) { }
                                    });
                                }
                            }
                        }
                        @Override public void onUserTranscript(String text, boolean isFinal) {
                            if (text != null && !text.trim().isEmpty()) {
                                t.userHasSpoken = true;
                                t.lastActivityAtMs = SystemClock.elapsedRealtime();
                            }
                            if (isFinal) {
                                t.commitTranscript("user", text);
                            } else {
                                t.appendDelta("user", text);
                            }
                        }
                        @Override public void onAssistantAudio(byte[] pcm) {
                            if (t.shouldDropPostGreetingAudio()) return;
                            t.greetingSawAudio = true;
                            t.lastActivityAtMs = SystemClock.elapsedRealtime();
                            t.recordAssistantAudio(pcm != null ? pcm.length : 0);
                            AiSession s = aiSession;
                            if (s != null && s.bridge_pcm != null) {
                                s.bridge_pcm.writeAssistantPcm(pcm);
                            }
                        }
                        @Override public void onAssistantText(String delta) {
                            if (t.shouldDropPostGreetingText()) return;
                            if (delta != null && !delta.trim().isEmpty()) {
                                t.greetingSawText = true;
                                t.lastActivityAtMs = SystemClock.elapsedRealtime();
                            }
                            t.appendDelta("assistant", delta);
                        }
                        @Override public void onAssistantDone(String fullText) {
                            if (t.shouldDropPostGreetingDone()) {
                                t.clearPendingAssistant();
                                return;
                            }
                            t.commitAssistantTranscript(fullText);
                            if (t.greetingConfigured && !t.userHasSpoken) {
                                t.greetingTextCommitted = true;
                            }
                        }
                        @Override public void onEvent(String type) {
                            t.recordVolcEvent(type);
                            if (t.greetingConfigured && !t.userHasSpoken) {
                                if (VolcRealtimeProtocol.AUDIO_DONE.equals(type) && t.greetingSawAudio) {
                                    t.greetingAudioDone = true;
                                    if (t.greetingDoneAtMs == 0L) t.greetingDoneAtMs = SystemClock.elapsedRealtime();
                                } else if (VolcRealtimeProtocol.RESPONSE_DONE.equals(type)
                                        && (t.greetingSawAudio || t.greetingSawText)) {
                                    t.greetingAudioDone = true;
                                    t.greetingResponseDone = true;
                                    if (t.greetingDoneAtMs == 0L) t.greetingDoneAtMs = SystemClock.elapsedRealtime();
                                }
                            }
                        }
                        @Override public void onError(VolcRealtimeSession.RealtimeError error) {
                            t.lastVolcError = error != null ? error.getMessage() : "volc_error";
                            stopAi(t.lastVolcError);
                        }
                        @Override public void onClosed() { }
                    });
            session.connect(cred, 12_000);
            t.pendingSession = session;
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    private void startAi(PhoneInCallService svc, Tracked t, boolean freshAnswer) {
        synchronized (this) {
            if (aiSession != null || aiStarting || !canStartAiFor(t, t.call)) return;
            aiStarting = true;
        }
        io.execute(() -> {
            try {
                if (!canStartAiFor(t, t.call)) return;
                ShellBridge bridge = ShellManager.get().bridge();
                if (bridge == null) {
                    failAiStart(svc, t, "no_shell");
                    return;
                }
                boolean hardwareMuted = false;
                try {
                    android.media.AudioManager am = (android.media.AudioManager) app.getSystemService(Context.AUDIO_SERVICE);
                    hardwareMuted = am != null && am.isMicrophoneMute();
                } catch (Throwable ignored) { }
                TelecomMuteLease lease = TelecomMuteLease.fromBaseline(svc.telecomMuted(), hardwareMuted);
                if (lease == null) {
                    failAiStart(svc, t, "mute_baseline");
                    return;
                }
                if (lease.needsMuteRequest()) {
                    if (!svc.requestMute(t.call, true)) {
                        failAiStart(svc, t, "mute_failed");
                        return;
                    }
                    lease.markMuteRequested();
                    long muteDeadline = SystemClock.elapsedRealtime() + 1500L;
                    while (SystemClock.elapsedRealtime() < muteDeadline
                            && (svc.telecomMuted() == null || !svc.telecomMuted())) {
                        SystemClock.sleep(40);
                    }
                    // 静音回调通常早于 aiSession 赋值到达，此处补齐租约确认，确保人工取消静音时立刻触发 user_takeover
                    if (Boolean.TRUE.equals(svc.telecomMuted())) {
                        lease.observeTelecomMute(true);
                    }
                }
                AudioOwner owner = new AudioOwner();
                Bundle open = bridge.openCallAudio(settings.audioModeWire(), owner);
                if (open != null && open.getBoolean("old_helper", false)) {
                    ShellManager.get().rebindShizukuUserServiceIfNeeded(app);
                    failAiStart(svc, t, "old_shell_helper_rebinding");
                    return;
                }
                if (open == null || !open.getBoolean("ready", false)) {
                    failAiStart(svc, t, "audio_open_failed");
                    return;
                }
                ParcelFileDescriptor down = open.getParcelable("downlink");
                ParcelFileDescriptor up = open.getParcelable("uplink");
                if (down == null || up == null) {
                    failAiStart(svc, t, "audio_pipe_missing");
                    return;
                }
                VolcRealtimeSession session = t.pendingSession;
                // preconnectVolc 第二个参数为 incoming，须传 !t.outgoing
                if (session == null && !preconnectVolc(t, !t.outgoing)) {
                    failAiStart(svc, t, "volc_missing");
                    return;
                }
                session = t.pendingSession;
                String greet = t.outgoing ? settings.outgoingGreeting() : settings.greeting();
                if (t.customOpening != null && !t.customOpening.isEmpty()) greet = t.customOpening;
                String trimmedGreet = greet != null ? greet.trim() : "";
                t.greetingConfigured = !trimmedGreet.isEmpty();
                t.sentGreetingText = trimmedGreet;
                if (!t.outgoing && t.matchedTaskId != null && !t.matchedTaskId.isEmpty()) {
                    t.taskKind = "incoming_task";
                }
                CallPcmBridge pcm = new CallPcmBridge(
                        new FileInputStream(down.getFileDescriptor()),
                        new FileOutputStream(up.getFileDescriptor()),
                        session, greet, new CallPcmBridge.Listener() {
                    @Override public void onTranscript(String role, String text, boolean isFinal) {
                        if (isFinal) t.commitTranscript(role, text);
                        else t.appendDelta(role, text);
                    }
                    @Override public void onFailure(String message) {
                        stopAi(message);
                    }
                    @Override public void onDownlinkFrame(int peak, long framesSent) {
                        t.recordDownlinkFrame(peak, framesSent);
                    }
                });
                // 最终绑定前复核通话归属、接管与结束状态，避免竞态重启 AI
                AiSession nextSession = new AiSession(t, owner, bridge, session, pcm, lease, svc, down, up);
                synchronized (this) {
                    if (aiSession != null || !canStartAiFor(t, t.call)) {
                        try { bridge.stopCallAudio(owner); } catch (Exception ignored) { }
                        try { session.close(); } catch (Exception ignored) { }
                        try { down.close(); } catch (Exception ignored) { }
                        try { up.close(); } catch (Exception ignored) { }
                        return;
                    }
                    // 先赋值 aiSession 再启动 pcm，避免开场白首帧音频返回早于 aiSession 就绪
                    aiSession = nextSession;
                }
                if (!t.outgoing && t.matchedTaskId != null && t.matchedTaskOneShot) {
                    incomingTasks.markCompleted(t.matchedTaskId);
                }
                if (!trimmedGreet.isEmpty()) {
                    t.commitTranscript("assistant", trimmedGreet);
                }
                pcm.start();
                long nowMono = SystemClock.elapsedRealtime();
                t.aiStartedAtMs = nowMono;
                t.lastActivityAtMs = nowMono;
                scheduleCallWatchdog(t);
            } catch (Exception e) {
                failAiStart(svc, t, "ai_start_failed");
            } finally {
                aiStarting = false;
            }
        });
    }

    private void failAiStart(PhoneInCallService svc, Tracked t, String reason) {
        if (aiSession != null) {
            stopAi(reason);
            return;
        }
        detail = reason;
        t.endReason = reason;
        if (svc != null && t.call != null) {
            svc.requestMute(t.call, false);
        }
        try {
            if (t.pendingSession != null) t.pendingSession.close();
        } catch (Exception ignored) { }
        t.pendingSession = null;
    }

    private void stopAi(String reason) {
        AiSession s;
        synchronized (this) {
            s = aiSession;
            aiSession = null;
            if (s != null) {
                // 同步标记接管与结束原因，防止 io 异步清理前收到 onDetailsChanged 重新拉起 AI
                if ("user_takeover".equals(reason)) s.tracked.takeover = true;
                if (s.tracked.endReason == null || s.tracked.endReason.isEmpty()) {
                    s.tracked.endReason = reason;
                }
            }
        }
        if (s == null) return;
        io.execute(() -> stopAiSync(s, reason));
    }

    /** 定期检查 AI 通话是否长期无声/静默/超长，触发自动挂断防止空耗模型额度。 */
    private void scheduleCallWatchdog(Tracked t) {
        main.removeCallbacks(t.watchdogRunnable);
        t.watchdogRunnable = () -> {
            if (t.finished || t.takeover) return;
            AiSession cur = aiSession;
            if (cur == null || cur.tracked != t) return;
            String reason = CallPolicy.evaluateWatchdog(
                    SystemClock.elapsedRealtime(),
                    t.aiStartedAtMs,
                    t.greetingDoneAtMs,
                    t.lastActivityAtMs,
                    t.userHasSpoken,
                    t.greetingConfigured);
            if (reason != null) {
                if (t.endReason == null || t.endReason.isEmpty()) t.endReason = reason;
                stopAi(reason);
                try {
                    if (t.call != null) t.call.disconnect();
                } catch (Exception ignored) { }
                return;
            }
            main.postDelayed(t.watchdogRunnable, 3_000L);
        };
        main.postDelayed(t.watchdogRunnable, 3_000L);
    }

    /** 必须在 io 线程内同步清理 AI 会话，并在停止后抓取最终音频统计供落盘诊断。 */
    private void stopAiSync(AiSession s, String reason) {
        if (s == null) return;
        main.removeCallbacks(s.tracked.watchdogRunnable);
        if (s.bridge_pcm != null) s.bridge_pcm.requestStop();
        try {
            if (s.bridge != null) {
                s.bridge.stopCallAudio(s.owner);
                Bundle st = s.bridge.callAudioStats(s.owner);
                if (st != null) s.tracked.audioStats = bundleToJson(st);
            }
        } catch (Exception ignored) { }
        try {
            s.session.close();
        } catch (Exception ignored) { }
        try {
            if (s.down != null) s.down.close();
        } catch (Exception ignored) { }
        try {
            if (s.up != null) s.up.close();
        } catch (Exception ignored) { }
        if (s.muteLease != null && s.svc != null) {
            TelecomMuteLease.Release rel = s.muteLease.beginRelease(s.svc.tracks(s.tracked.call));
            if (rel == TelecomMuteLease.Release.REQUEST_UNMUTE) {
                s.svc.requestMute(s.tracked.call, false);
            }
        }
        s.tracked.flushPendingTranscripts();
        if ("user_takeover".equals(reason)) s.tracked.takeover = true;
        if (s.tracked.endReason == null || s.tracked.endReason.isEmpty()) {
            s.tracked.endReason = reason;
        }
    }

    private void finishTracked(Tracked t, String reason) {
        if (t.finished) return;
        t.finished = true;
        if (pendingOutgoing == t) pendingOutgoing = null;
        main.removeCallbacks(t.timeoutRunnable);
        main.removeCallbacks(t.watchdogRunnable);
        final AiSession activeForCall;
        if (aiSession != null && aiSession.tracked == t) {
            activeForCall = aiSession;
            aiSession = null;
        } else {
            activeForCall = null;
        }
        final long end = System.currentTimeMillis();
        // 在 io 线程顺序完成停止、抓音频统计、落盘和 Webhook 回推，消除历史记录缺失 end_reason/diagnostics 的竞态
        io.execute(() -> {
            if (activeForCall != null) {
                stopAiSync(activeForCall, reason);
            } else {
                t.flushPendingTranscripts();
            }
            boolean shouldRecord = CallPolicy.shouldRecordCallHistory(
                    t.outgoing, t.answeredByAi, t.aiStartedAtMs > 0L,
                    t.transcriptJson().length() > 0);
            if (t.startedAt > 0 && shouldRecord) {
                try {
                    CallHistory.Entry e = new CallHistory.Entry(buildHistoryJson(t, end, reason));
                    history.append(e);
                    Webhooks.dispatchCallSummaryWebhook(app, e.toJson());
                } catch (Exception ignored) { }
            }
            try {
                if (t.pendingSession != null) t.pendingSession.close();
            } catch (Exception ignored) { }
            t.pendingSession = null;
        });
    }

    private JSONObject buildHistoryJson(Tracked t, long end, String reason) throws Exception {
        JSONObject o = new JSONObject();
        o.put("id", t.id);
        o.put("number", t.number);
        o.put("name", t.name);
        o.put("direction", t.outgoing ? "outgoing" : "incoming");
        o.put("mode", settings.answerMode().wire());
        o.put("started_at", t.startedAt);
        o.put("ended_at", end);
        o.put("duration_sec", t.startedAt > 0 ? (int) ((end - t.startedAt) / 1000L) : 0);
        o.put("status", reason);
        if (t.endReason != null && !t.endReason.isEmpty()) o.put("end_reason", t.endReason);
        o.put("takeover", t.takeover);
        o.put("goal", t.goal);
        if (t.taskKind != null && !t.taskKind.isEmpty()) o.put("task_kind", t.taskKind);
        JSONArray transcriptArr = t.transcriptJson();
        int durSec = t.startedAt > 0 ? (int) ((end - t.startedAt) / 1000L) : 0;
        String finalEndReason = (t.endReason != null && !t.endReason.isEmpty()) ? t.endReason : reason;
        java.util.List<String> callerLines = new java.util.ArrayList<>();
        java.util.List<String> aiLines = new java.util.ArrayList<>();
        for (int i = 0; i < transcriptArr.length(); i++) {
            JSONObject line = transcriptArr.optJSONObject(i);
            if (line == null) continue;
            String txt = line.optString("text", "").trim();
            if (txt.isEmpty()) continue;
            if ("assistant".equals(line.optString("role"))) aiLines.add(txt);
            else callerLines.add(txt);
        }
        CallPolicy.CallDigest digest = CallPolicy.buildCallDigest(
                t.outgoing ? "outgoing" : "incoming", durSec, t.goal,
                finalEndReason, t.takeover, callerLines, aiLines);
        if (!digest.brief.isEmpty()) o.put("summary_brief", digest.brief);
        JSONObject extracted = new JSONObject();
        extracted.put("outcome", digest.outcome);
        if (!digest.pickupCodes.isEmpty()) extracted.put("pickup_codes", new JSONArray(digest.pickupCodes));
        if (!digest.times.isEmpty()) extracted.put("times", new JSONArray(digest.times));
        if (!digest.phoneNumbers.isEmpty()) extracted.put("phone_numbers", new JSONArray(digest.phoneNumbers));
        o.put("extracted", extracted);
        o.put("transcript", transcriptArr);
        o.put("diagnostics", t.diagnosticsJson());
        return o;
    }

    // --- RPC for RpcDispatcher ---

    public JSONObject rpcStatus() throws Exception {
        JSONObject o = new JSONObject();
        o.put("companion_supported", access.supported());
        o.put("companion_ready", access.ready());
        o.put("enabled", settings.enabled());
        o.put("answer_mode", settings.answerMode().wire());
        o.put("audio_mode", settings.audioModeWire());
        o.put("ring_timeout_sec", settings.ringTimeoutSeconds());
        o.put("credentials_configured", credentials.configured());
        o.put("audio_verified", settings.audioVerified());
        o.put("webhook_configured", Webhooks.isConfigured(app));
        ShellBridge bridge = ShellManager.get().bridge();
        String probeReason = "";
        if (bridge != null) {
            try {
                Bundle probe = bridge.probeCallAudio(settings.audioModeWire());
                if (probe != null && probe.getBoolean("old_helper", false)) {
                    ShellManager.get().rebindShizukuUserServiceIfNeeded(app);
                    detail = "old_shell_helper_rebinding";
                }
                if (probe != null) {
                    o.put("audio_probe", bundleToJson(probe));
                    if (!probe.getBoolean("ready", false)) {
                        probeReason = probe.getString("reason", "");
                    }
                }
            } catch (Exception ignored) { }
        }
        o.put("scheduled_tasks", tasks.toJson());
        o.put("incoming_tasks", incomingTasks.toJson());
        o.put("default_sim_slot", settings.defaultSimSlot());
        o.put("sim_cards", simCardsJson());
        o.put("history", history.toJsonArray(10));
        Tracked active = activeTracked();
        if (active != null) {
            o.put("call_id", active.id);
            o.put("phase", active.call == null ? "dialing" : phaseName(active.call.getState()));
            o.put("ai_active", aiSession != null);
            o.put("caller", active.number);
            o.put("caller_name", active.name);
            o.put("transcript", active.transcriptJson());
            AiSession cur = aiSession;
            if (cur != null && cur.tracked == active && cur.bridge != null) {
                try {
                    Bundle st = cur.bridge.callAudioStats(cur.owner);
                    if (st != null) active.audioStats = bundleToJson(st);
                } catch (Exception ignored) { }
            }
            o.put("diagnostics", active.diagnosticsJson());
        }
        String statusDetail = CallPolicy.buildStatusDetail(
                settings.enabled(),
                access.hasPhonePermissions(),
                bridge != null,
                access.supported(),
                access.ready(),
                settings.audioVerified(),
                credentials.configured(),
                detail,
                probeReason);
        o.put("detail", statusDetail);
        return o;
    }

    /** 轻量拉取通话摘要并支持已读确认（ack_ids）与可选长轮询（wait_ms），不触发音频探针。 */
    public JSONObject rpcSummaries(JSONObject p) throws Exception {
        List<String> ackIds = new ArrayList<>();
        JSONArray ackArr = p != null ? p.optJSONArray("ack_ids") : null;
        if (ackArr != null) {
            for (int i = 0; i < ackArr.length(); i++) {
                String id = ackArr.optString(i, "").trim();
                if (!id.isEmpty()) ackIds.add(id);
            }
        }
        int acked = history.ackSummaries(ackIds);
        boolean unreadOnly = p == null || p.optBoolean("unread_only", true);
        int limit = Math.max(1, Math.min(100, p != null ? p.optInt("limit", 20) : 20));
        long waitMs = Math.max(0L, Math.min(55_000L, p != null ? p.optLong("wait_ms", 0L) : 0L));
        boolean waitAfterAck = p != null && p.optBoolean("wait_after_ack", false);
        if (CallPolicy.shouldWaitForSummaries(unreadOnly, waitMs, ackIds.size(), waitAfterAck)) {
            history.waitForUnreadSummary(waitMs);
        }
        JSONObject o = new JSONObject();
        o.put("summaries", history.summariesJsonArray(unreadOnly, limit));
        o.put("pending_count", history.pendingSummaryCount());
        o.put("acked_count", acked);
        return o;
    }

    /** 按姓名唯一解析联系人；无权限、重名或未找到时写入结构化错误并返回 null。 */
    private CallPolicy.ContactCandidate resolveUniqueContact(String contact, JSONObject[] errOut) throws Exception {
        PhoneContacts.NameLookup lookup = PhoneContacts.matchNameChecked(app, contact);
        if (!lookup.readable) {
            errOut[0] = error("permission", "Contacts are unreadable or READ_CONTACTS permission is not granted.");
            return null;
        }
        CallPolicy.ContactMatchResult match = lookup.match;
        if (match.status == CallPolicy.ContactMatchResult.Status.UNIQUE) {
            return match.unique;
        }
        String code = match.status == CallPolicy.ContactMatchResult.Status.AMBIGUOUS
                ? "ambiguous_contact" : "contact_not_found";
        String msg = match.status == CallPolicy.ContactMatchResult.Status.AMBIGUOUS
                ? "Multiple contacts matched \"" + contact + "\"; specify a number or disambiguate."
                : "No matching contact found for \"" + contact + "\".";
        JSONObject err = error(code, msg);
        err.put("query", contact);
        JSONArray cands = new JSONArray();
        for (CallPolicy.ContactCandidate c : match.candidates) {
            JSONObject item = new JSONObject();
            item.put("name", c.name);
            item.put("tail", c.tail);
            cands.put(item);
        }
        err.put("candidates", cands);
        errOut[0] = err;
        return null;
    }

    /**
     * 解析显式传入的预约时间（at_ms 或 schedule_at）。
     * 仅当两个字段均完全省略时返回 0L 表示立即执行；只要显式传入字段（含 null / 空串 / 错误类型），
     * 解析失败、已过期或过近一律通过 errOut 报错，绝不静默回退立即拨号或沿用旧时间。
     */
    private long parseExplicitScheduleMs(JSONObject p, long minLeadMs, JSONObject[] errOut) throws Exception {
        boolean hasAt = p.has("at_ms");
        boolean hasWhen = p.has("schedule_at");
        if (!hasAt && !hasWhen) return 0L;
        long now = System.currentTimeMillis();
        long resolvedAt = 0L;
        if (hasAt) {
            Object rawAt = p.opt("at_ms");
            if (p.isNull("at_ms") || !(rawAt instanceof Number)) {
                errOut[0] = error("invalid_args", "Invalid at_ms timestamp; omit at_ms for immediate dialing");
                return -1L;
            }
            double dv = ((Number) rawAt).doubleValue();
            if (Double.isNaN(dv) || Double.isInfinite(dv) || dv != Math.floor(dv) || dv <= 0d) {
                errOut[0] = error("invalid_args", "Invalid at_ms timestamp");
                return -1L;
            }
            long at = ((Number) rawAt).longValue();
            if (at <= 0L) {
                errOut[0] = error("invalid_args", "Invalid at_ms timestamp");
                return -1L;
            }
            if (at <= now + minLeadMs) {
                errOut[0] = error("past_time", "Scheduled dial time has already passed or is too soon");
                return -1L;
            }
            resolvedAt = at;
        }
        if (hasWhen) {
            Object rawWhen = p.opt("schedule_at");
            if (p.isNull("schedule_at") || !(rawWhen instanceof String)) {
                errOut[0] = error("invalid_args", "Invalid schedule_at time; omit schedule_at for immediate dialing");
                return -1L;
            }
            String when = ((String) rawWhen).trim();
            if (when.isEmpty()) {
                errOut[0] = error("invalid_args", "Invalid schedule_at time");
                return -1L;
            }
            long parsed = DialScheduleTime.resolveEpochMs(when, java.time.ZoneId.systemDefault());
            if (parsed <= 0L) {
                errOut[0] = error("invalid_args", "Invalid or past schedule_at time: " + when);
                return -1L;
            }
            if (parsed <= now + minLeadMs) {
                errOut[0] = error("past_time", "Scheduled dial time is too soon");
                return -1L;
            }
            if (resolvedAt == 0L) resolvedAt = parsed;
        }
        return resolvedAt;
    }

    public JSONObject rpcDial(JSONObject p) throws Exception {
        String rawNumber = p.optString("number", "").trim();
        String number = CallPolicy.outgoingNumber(rawNumber);
        String matchedContact = "";
        if (number == null) {
            String contact = p.optString("contact_name", "").trim();
            if (contact.isEmpty()) contact = rawNumber;
            if (contact.isEmpty()) return error("invalid_number", "Invalid dial target");
            JSONObject[] errOut = new JSONObject[1];
            CallPolicy.ContactCandidate cand = resolveUniqueContact(contact, errOut);
            if (cand == null) return errOut[0];
            number = cand.number;
            matchedContact = cand.name;
        }
        String goal = p.optString("goal", p.optString("task", ""));
        String opening = p.optString("opening", "");
        int simSlot = CallPolicy.normalizeSimSlot(p.optInt("sim_slot", CallPolicy.SIM_SLOT_DEFAULT));
        int effectiveSlot = CallPolicy.resolveEffectiveSimSlot(simSlot, settings.defaultSimSlot());
        JSONObject[] timeErr = new JSONObject[1];
        long at = parseExplicitScheduleMs(p, 1_000L, timeErr);
        if (timeErr[0] != null) return timeErr[0];
        if (at > 0L) {
            String id = UUID.randomUUID().toString();
            String resolvedName = !matchedContact.isEmpty() ? matchedContact : PhoneContacts.displayName(app, number);
            boolean exact;
            synchronized (dialTaskLock) {
                tasks.add(new ScheduledDialStore.Task(id, number, resolvedName == null ? "" : resolvedName,
                        goal, opening, at, "pending", simSlot));
                exact = DialAlarm.schedule(app, id, at);
            }
            JSONObject ok = new JSONObject();
            ok.put("ok", true);
            ok.put("outcome", "sent");
            ok.put("scheduled", true);
            ok.put("exact_alarm", exact);
            ok.put("task_id", id);
            ok.put("at_ms", at);
            ok.put("sim_slot", simSlot);
            ok.put("effective_sim_slot", effectiveSlot);
            if (!matchedContact.isEmpty()) {
                ok.put("matched_contact", matchedContact);
                ok.put("matched_tail", CallPolicy.phoneTail(number));
            }
            return ok;
        }
        String scheduledTaskId = p.optString("scheduled_task_id", "").trim();
        JSONObject res = dialNow(number, goal, opening, simSlot, scheduledTaskId.isEmpty() ? "" : "scheduled_dial");
        if (!matchedContact.isEmpty() && res.optBoolean("ok", false)) {
            res.put("matched_contact", matchedContact);
            res.put("matched_tail", CallPolicy.phoneTail(number));
        }
        return res;
    }

    /** 统一远程管理来电接听任务与预约外呼任务（供 MCP call_tasks 调用）。 */
    public JSONObject rpcTasks(JSONObject p) throws Exception {
        String act = p != null ? p.optString("action", "list").trim().toLowerCase(java.util.Locale.ROOT) : "list";
        if ("list".equals(act)) {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("incoming_tasks", incomingTasks.toJson());
            o.put("scheduled_tasks", tasks.toJson());
            o.put("default_sim_slot", settings.defaultSimSlot());
            o.put("sim_cards", simCardsJson());
            return o;
        }
        if ("create_incoming".equals(act)) {
            String title = p.optString("title", "").trim();
            String inst = p.optString("instruction", p.optString("goal", "")).trim();
            if (title.isEmpty() && inst.isEmpty()) {
                return error("missing_instruction", "Provide title or instruction for the incoming task");
            }
            String rawNum = p.optString("number", "").trim();
            String contactName = p.optString("contact_name", "").trim();
            if (!rawNum.isEmpty()) {
                if (CallPolicy.incomingNumber(rawNum) == null) {
                    return error("invalid_number", "Invalid incoming number");
                }
            } else if (!contactName.isEmpty()) {
                JSONObject[] errOut = new JSONObject[1];
                CallPolicy.ContactCandidate cand = resolveUniqueContact(contactName, errOut);
                if (cand == null) return errOut[0];
                rawNum = cand.number;
                contactName = cand.name;
            }
            String trigger = p.optString("trigger_mode", CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE)
                    .trim().toUpperCase(java.util.Locale.ROOT);
            if (!CallPolicy.IncomingTaskRule.TRIGGER_TIMEOUT.equals(trigger)) {
                trigger = CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE;
            }
            String opening = p.optString("opening", "").trim();
            boolean enabled = p.optBoolean("enabled", true);
            boolean oneShot = p.optBoolean("one_shot", true);
            String id = saveIncomingTask(null, title, rawNum, contactName, trigger, inst, opening, enabled, oneShot);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("outcome", "sent");
            o.put("task_id", id);
            o.put("incoming_tasks", incomingTasks.toJson());
            return o;
        }
        if ("update_incoming".equals(act)) {
            String id = p.optString("task_id", "").trim();
            CallPolicy.IncomingTaskRule cur = incomingTasks.get(id);
            if (cur == null) return error("not_found", "Unknown incoming task_id");
            String title = p.has("title") ? p.optString("title", "").trim() : cur.title;
            boolean hasNum = p.has("number");
            boolean hasName = p.has("contact_name");
            String rawNum = hasNum ? (p.isNull("number") ? "" : p.optString("number", "").trim()) : cur.number;
            String contactName;
            if (hasName) {
                contactName = p.isNull("contact_name") ? "" : p.optString("contact_name", "").trim();
            } else if (hasNum && !samePhoneNumber(cur.number, rawNum)) {
                // 仅修改号码（或清空号码）时丢弃旧联系人姓名，交由后续按新号码重查通讯录
                contactName = "";
            } else {
                contactName = cur.contactName;
            }
            if (hasNum && !rawNum.isEmpty() && CallPolicy.incomingNumber(rawNum) == null) {
                return error("invalid_number", "Invalid incoming number");
            }
            if (hasName && !hasNum && !contactName.isEmpty()) {
                JSONObject[] errOut = new JSONObject[1];
                CallPolicy.ContactCandidate cand = resolveUniqueContact(contactName, errOut);
                if (cand == null) return errOut[0];
                rawNum = cand.number;
                contactName = cand.name;
            } else if (rawNum.isEmpty() && !contactName.isEmpty()) {
                // 不允许出现「有联系人名但号码为空」的半残状态
                JSONObject[] errOut = new JSONObject[1];
                CallPolicy.ContactCandidate cand = resolveUniqueContact(contactName, errOut);
                if (cand == null) return errOut[0];
                rawNum = cand.number;
                contactName = cand.name;
            }
            String trigger = p.has("trigger_mode")
                    ? p.optString("trigger_mode", cur.triggerMode).trim().toUpperCase(java.util.Locale.ROOT)
                    : cur.triggerMode;
            String inst = p.has("instruction") ? p.optString("instruction", "").trim()
                    : (p.has("goal") ? p.optString("goal", "").trim() : cur.instruction);
            String opening = p.has("opening") ? p.optString("opening", "").trim() : cur.opening;
            boolean enabled = p.has("enabled") ? p.optBoolean("enabled", cur.enabled) : cur.enabled;
            boolean oneShot = p.has("one_shot") ? p.optBoolean("one_shot", cur.oneShot) : cur.oneShot;
            saveIncomingTask(id, title, rawNum, contactName, trigger, inst, opening, enabled, oneShot);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("outcome", "sent");
            o.put("task_id", id);
            o.put("incoming_tasks", incomingTasks.toJson());
            return o;
        }
        if ("toggle_incoming".equals(act)) {
            String id = p.optString("task_id", "").trim();
            CallPolicy.IncomingTaskRule cur = incomingTasks.get(id);
            if (cur == null) return error("not_found", "Unknown incoming task_id");
            boolean next = p.has("enabled") ? p.optBoolean("enabled", !cur.enabled) : !cur.enabled;
            toggleIncomingTask(id, next);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("outcome", "sent");
            o.put("task_id", id);
            o.put("enabled", next);
            return o;
        }
        if ("delete_incoming".equals(act)) {
            String id = p.optString("task_id", "").trim();
            if (incomingTasks.get(id) == null) return error("not_found", "Unknown incoming task_id");
            deleteIncomingTask(id);
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("outcome", "sent");
            o.put("task_id", id);
            return o;
        }
        if ("create_dial".equals(act)) {
            JSONObject[] timeErr = new JSONObject[1];
            long at = parseExplicitScheduleMs(p, 5_000L, timeErr);
            if (timeErr[0] != null) return timeErr[0];
            if (at <= 0L) {
                return error("past_time", "create_dial requires a future schedule_at or at_ms (use call_dial for immediate dialing)");
            }
            JSONObject copy = new JSONObject(p.toString());
            copy.remove("schedule_at");
            copy.put("at_ms", at);
            return rpcDial(copy);
        }
        if ("update_dial".equals(act)) {
            String id = p.optString("task_id", "").trim();
            synchronized (dialTaskLock) {
                ScheduledDialStore.Task cur = tasks.get(id);
                if (cur == null) return error("not_found", "Unknown scheduled dial task_id");
                if (!"pending".equals(cur.status) && !"paused".equals(cur.status)) {
                    return error("invalid_action", "Cannot edit a " + cur.status + " scheduled dial; create a new task instead.");
                }
                boolean hasNum = p.has("number");
                boolean hasName = p.has("contact_name");
                String rawNum = hasNum ? (p.isNull("number") ? "" : p.optString("number", "").trim()) : cur.number;
                String contactName;
                if (hasName) {
                    contactName = p.isNull("contact_name") ? "" : p.optString("contact_name", "").trim();
                } else if (hasNum && !samePhoneNumber(cur.number, rawNum)) {
                    // 只改号码时不沿用旧联系人姓名，由 saveScheduledDial 按新号码重新查姓名（查不到则留空显示号码）
                    contactName = "";
                } else {
                    contactName = cur.name;
                }
                if (hasNum && CallPolicy.outgoingNumber(rawNum) == null) {
                    return error("invalid_number", "Invalid dial number");
                }
                if (hasName && !hasNum && !contactName.isEmpty()) {
                    JSONObject[] errOut = new JSONObject[1];
                    CallPolicy.ContactCandidate cand = resolveUniqueContact(contactName, errOut);
                    if (cand == null) return errOut[0];
                    rawNum = cand.number;
                    contactName = cand.name;
                }
                String goal = p.has("goal") ? p.optString("goal", "").trim()
                        : (p.has("instruction") ? p.optString("instruction", "").trim() : cur.goal);
                String opening = p.has("opening") ? p.optString("opening", "").trim() : cur.opening;
                int simSlot = p.has("sim_slot")
                        ? CallPolicy.normalizeSimSlot(p.optInt("sim_slot", cur.simSlot))
                        : cur.simSlot;
                long at = cur.atMs;
                if (p.has("at_ms") || p.has("schedule_at")) {
                    JSONObject[] timeErr = new JSONObject[1];
                    at = parseExplicitScheduleMs(p, 5_000L, timeErr);
                    if (timeErr[0] != null) return timeErr[0];
                }
                String err = saveScheduledDial(id, rawNum, contactName, goal, opening, at, simSlot);
                if (err != null) return error(err, "Failed to update scheduled dial: " + err);
                ScheduledDialStore.Task updated = tasks.get(id);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("outcome", "sent");
                o.put("task_id", id);
                o.put("at_ms", at);
                o.put("status", updated != null ? updated.status : cur.status);
                o.put("sim_slot", simSlot);
                o.put("effective_sim_slot", CallPolicy.resolveEffectiveSimSlot(simSlot, settings.defaultSimSlot()));
                return o;
            }
        }
        if ("toggle_dial".equals(act)) {
            String id = p.optString("task_id", "").trim();
            synchronized (dialTaskLock) {
                ScheduledDialStore.Task cur = tasks.get(id);
                if (cur == null) return error("not_found", "Unknown scheduled dial task_id");
                boolean wantEnabled = p.has("enabled") ? p.optBoolean("enabled", !"pending".equals(cur.status)) : !"pending".equals(cur.status);
                if (wantEnabled && !"pending".equals(cur.status)) {
                    if (!toggleScheduledDialPaused(id)) return error("past_time", "Scheduled dial time has already passed");
                } else if (!wantEnabled && "pending".equals(cur.status)) {
                    toggleScheduledDialPaused(id);
                }
                ScheduledDialStore.Task after = tasks.get(id);
                JSONObject o = new JSONObject();
                o.put("ok", true);
                o.put("outcome", "sent");
                o.put("task_id", id);
                o.put("status", after != null ? after.status : cur.status);
                return o;
            }
        }
        if ("cancel_dial".equals(act)) {
            String id = p.optString("task_id", "").trim();
            synchronized (dialTaskLock) {
                if (tasks.get(id) == null) return error("not_found", "Unknown scheduled dial task_id");
                cancelScheduledDial(id);
            }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("outcome", "sent");
            o.put("task_id", id);
            o.put("status", "cancelled");
            return o;
        }
        if ("delete_dial".equals(act)) {
            String id = p.optString("task_id", "").trim();
            synchronized (dialTaskLock) {
                if (tasks.get(id) == null) return error("not_found", "Unknown scheduled dial task_id");
                deleteScheduledDial(id);
            }
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("outcome", "sent");
            o.put("task_id", id);
            return o;
        }
        return error("invalid_action", "Unsupported call_tasks action: " + act);
    }

    public JSONObject rpcAnswer(JSONObject p) throws Exception {
        String id = p.optString("call_id", "");
        Tracked t = findById(id);
        if (t == null) return error("unknown_call", "Unknown call_id");
        if (t.call == null || t.call.getState() != Call.STATE_RINGING) return error("not_ringing", "Call is not ringing");
        PhoneInCallService svc = PhoneInCallServiceHolder.get();
        if (svc == null) return error("no_incall", "InCallService not bound");
        attemptAnswer(svc, t);
        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        ok.put("outcome", "sent");
        return ok;
    }

    public JSONObject rpcHangup(JSONObject p) throws Exception {
        String id = p.optString("call_id", "");
        Tracked t = findById(id);
        if (t == null) return error("unknown_call", "Unknown call_id");
        if (t.call == null) return error("unknown_call", "Call is not active");
        t.call.disconnect();
        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        ok.put("outcome", "sent");
        return ok;
    }

    private JSONObject dialNow(String number, String goal, String opening, int requestedSimSlot, String taskKind) throws Exception {
        if (app.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) {
            return error("permission", "CALL_PHONE not granted");
        }
        TelecomManager telecom = (TelecomManager) app.getSystemService(Context.TELECOM_SERVICE);
        if (telecom == null) return error("telecom", "Telecom unavailable");
        int effectiveSlot = CallPolicy.resolveEffectiveSimSlot(requestedSimSlot, settings.defaultSimSlot());
        Tracked t = new Tracked(null);
        t.outgoing = true;
        t.taskKind = taskKind != null ? taskKind : "";
        t.number = number;
        t.expectedNumber = number;
        t.name = PhoneContacts.displayName(app, number);
        t.goal = goal;
        t.customOpening = opening;
        t.startedAt = System.currentTimeMillis();
        t.aiPlanned = true;
        synchronized (this) {
            if (pendingOutgoing != null && SystemClock.elapsedRealtime() - pendingOutgoingAt > 30_000L) {
                pendingOutgoing = null;
            }
            if (pendingOutgoing != null) {
                return error("busy", "Another outgoing call is already pending; wait briefly and retry.");
            }
            pendingOutgoing = t;
            pendingOutgoingAt = SystemClock.elapsedRealtime();
        }
        Uri uri = Uri.fromParts("tel", number, null);
        Bundle extras = new Bundle();
        PhoneAccountHandle handle = resolvePhoneAccountHandle(telecom, effectiveSlot);
        if (handle != null) {
            extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle);
        }
        try {
            telecom.placeCall(uri, extras);
        } catch (Throwable e) {
            synchronized (this) {
                if (pendingOutgoing == t) pendingOutgoing = null;
            }
            return error("telecom", "Failed to place call: " + e.getMessage());
        }
        JSONObject ok = new JSONObject();
        ok.put("ok", true);
        ok.put("outcome", "sent");
        ok.put("call_id", t.id);
        ok.put("sim_slot", effectiveSlot);
        ok.put("sim_handle_selected", handle != null);
        return ok;
    }

    /** 可用 SIM 卡槽展示信息（用于设置下拉框与 call_status 汇报）。 */
    public static final class SimCardInfo {
        public final int slot;
        public final String carrier;
        public final int subId;

        public SimCardInfo(int slot, String carrier, int subId) {
            this.slot = slot;
            this.carrier = carrier == null ? "" : carrier;
            this.subId = subId;
        }
    }

    /** 读取当前已插卡的 SIM 槽位与运营商名（无权限时返回空列表）。 */
    public List<SimCardInfo> listSimCards() {
        ArrayList<SimCardInfo> out = new ArrayList<>();
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP_MR1) return out;
        if (app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return out;
        }
        try {
            SubscriptionManager sm = (SubscriptionManager) app.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            if (sm == null) return out;
            List<SubscriptionInfo> subs = sm.getActiveSubscriptionInfoList();
            if (subs == null) return out;
            for (SubscriptionInfo info : subs) {
                int slot = info.getSimSlotIndex() + 1;
                if (slot != CallPolicy.SIM_SLOT_1 && slot != CallPolicy.SIM_SLOT_2) continue;
                CharSequence disp = info.getDisplayName();
                CharSequence carr = info.getCarrierName();
                String label = disp != null && disp.length() > 0 ? disp.toString().trim()
                        : (carr != null ? carr.toString().trim() : "");
                out.add(new SimCardInfo(slot, label, info.getSubscriptionId()));
            }
            java.util.Collections.sort(out, (a, b) -> Integer.compare(a.slot, b.slot));
        } catch (Throwable ignored) { }
        return out;
    }

    private JSONArray simCardsJson() {
        JSONArray arr = new JSONArray();
        for (SimCardInfo s : listSimCards()) {
            try {
                JSONObject o = new JSONObject();
                o.put("slot", s.slot);
                o.put("carrier", s.carrier);
                o.put("sub_id", s.subId);
                arr.put(o);
            } catch (Exception ignored) { }
        }
        return arr;
    }

    /** 按目标 SIM 卡槽（1=卡1，2=卡2）解析对应的 Telecom PhoneAccountHandle。 */
    private PhoneAccountHandle resolvePhoneAccountHandle(TelecomManager telecom, int effectiveSlot) {
        if (effectiveSlot != CallPolicy.SIM_SLOT_1 && effectiveSlot != CallPolicy.SIM_SLOT_2) return null;
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null;
        if (app.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) != PackageManager.PERMISSION_GRANTED) {
            return null;
        }
        try {
            List<PhoneAccountHandle> accounts = telecom.getCallCapablePhoneAccounts();
            if (accounts == null || accounts.isEmpty()) return null;
            int targetSubId = -1;
            String targetIccId = null;
            SubscriptionManager sm = (SubscriptionManager) app.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE);
            if (sm != null) {
                List<SubscriptionInfo> subs = sm.getActiveSubscriptionInfoList();
                if (subs != null) {
                    for (SubscriptionInfo info : subs) {
                        if (info.getSimSlotIndex() == effectiveSlot - 1) {
                            targetSubId = info.getSubscriptionId();
                            targetIccId = info.getIccId();
                            break;
                        }
                    }
                }
            }
            if (targetSubId >= 0) {
                String subStr = String.valueOf(targetSubId);
                for (PhoneAccountHandle h : accounts) {
                    String hid = h.getId();
                    if (hid == null) continue;
                    if (subStr.equals(hid)) return h;
                    if (targetIccId != null && !targetIccId.isEmpty() && hid.contains(targetIccId)) return h;
                }
                for (PhoneAccountHandle h : accounts) {
                    String hid = h.getId();
                    if (hid != null && (hid.endsWith(":" + subStr) || hid.contains(subStr))) return h;
                }
            }
            // 兜底：部分定制 ROM 的 PhoneAccountHandle ID 为不透明哈希，按卡槽顺序匹配
            int idx = effectiveSlot - 1;
            if (idx >= 0 && idx < accounts.size()) {
                return accounts.get(idx);
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private Tracked findById(String id) {
        for (Tracked t : tracked.values()) {
            if (t.id.equals(id)) return t;
        }
        if (aiSession != null && aiSession.tracked.id.equals(id)) return aiSession.tracked;
        if (pendingOutgoing != null && pendingOutgoing.id.equals(id)) return pendingOutgoing;
        return null;
    }

    private Tracked activeTracked() {
        if (aiSession != null) return aiSession.tracked;
        if (pendingOutgoing != null) return pendingOutgoing;
        for (Tracked t : tracked.values()) {
            if (t.call != null && t.call.getState() != Call.STATE_DISCONNECTED) return t;
        }
        return null;
    }

    private static JSONObject error(String code, String msg) throws Exception {
        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("outcome", "not_sent");
        o.put("error_code", code);
        o.put("error", msg);
        o.put("message", msg);
        return o;
    }

    private static JSONObject bundleToJson(Bundle b) throws Exception {
        JSONObject o = new JSONObject();
        for (String k : b.keySet()) {
            Object v = b.get(k);
            if (v instanceof Bundle) o.put(k, bundleToJson((Bundle) v));
            else o.put(k, v);
        }
        return o;
    }

    private static String phaseName(int state) {
        switch (state) {
            case Call.STATE_RINGING: return "ringing";
            case Call.STATE_ACTIVE: return "active";
            case Call.STATE_DIALING: return "dialing";
            case Call.STATE_DISCONNECTED: return "disconnected";
            default: return "unknown";
        }
    }

    private String number(Call call) {
        if (call.getDetails() == null || call.getDetails().getHandle() == null) return null;
        String s = call.getDetails().getHandle().getSchemeSpecificPart();
        return CallPolicy.incomingNumber(s);
    }

    // --- UI 便捷查询与任务管理（主页与设置共用） ---

    /** 返回最近通话记录（按时间倒序，最新在前）。 */
    public List<CallHistory.Entry> recentHistory(int limit) {
        List<CallHistory.Entry> list = new ArrayList<>(history.recent(limit));
        java.util.Collections.reverse(list);
        return list;
    }

    /** 清空全部本地通话记录，返回清除条数。 */
    public int clearCallHistory() {
        return history.clearAll();
    }

    /** 按 ID 删除单条本地通话记录。 */
    public boolean deleteCallHistory(String id) {
        return history.deleteById(id);
    }

    /** 返回预约外呼任务列表（按预约时间升序，待执行优先）。 */
    public List<ScheduledDialStore.Task> listScheduledDials() {
        tasks.pruneBefore(System.currentTimeMillis());
        List<ScheduledDialStore.Task> all = tasks.list();
        java.util.Collections.sort(all, (a, b) -> {
            int pa = "pending".equals(a.status) ? 0 : "paused".equals(a.status) ? 1 : 2;
            int pb = "pending".equals(b.status) ? 0 : "paused".equals(b.status) ? 1 : 2;
            if (pa != pb) return Integer.compare(pa, pb);
            return Long.compare(a.atMs, b.atMs);
        });
        return all;
    }

    /**
     * 新增或更新预约外呼任务：
     * - existingId 为空：新增 pending 任务并挂接闹钟；
     * - existingId 非空：严格更新已有记录，找不到返回 "not_found"（禁止补插或挂闹钟），
     *   终态返回 "invalid_action"，保留 paused 状态不重挂闹钟；若号码变更且未指定新姓名，重查通讯录姓名。
     */
    public String saveScheduledDial(String existingId, String rawNumber, String name,
                                    String goal, String opening, long atMs, int simSlot) {
        String number = CallPolicy.outgoingNumber(rawNumber);
        if (number == null) return "invalid_number";
        boolean isEdit = existingId != null && !existingId.trim().isEmpty();
        synchronized (dialTaskLock) {
            if (isEdit) {
                String id = existingId.trim();
                ScheduledDialStore.Task cur = tasks.get(id);
                if (cur == null) return "not_found";
                if (!"pending".equals(cur.status) && !"paused".equals(cur.status)) {
                    return "invalid_action";
                }
                String status = cur.status;
                boolean timeChanged = atMs != cur.atMs;
                if ((timeChanged || "pending".equals(status)) && atMs <= System.currentTimeMillis() + 5_000L) {
                    return "past_time";
                }
                String trimmedName = name == null ? "" : name.trim();
                boolean numChanged = !samePhoneNumber(cur.number, number);
                String resolvedName;
                if (trimmedName.isEmpty() || (numChanged && trimmedName.equals(cur.name))) {
                    resolvedName = PhoneContacts.displayName(app, number);
                } else {
                    resolvedName = trimmedName;
                }
                ScheduledDialStore.Task next = new ScheduledDialStore.Task(
                        id, number, resolvedName == null ? "" : resolvedName,
                        goal == null ? "" : goal.trim(),
                        opening == null ? "" : opening.trim(),
                        atMs, status, CallPolicy.normalizeSimSlot(simSlot));
                DialAlarm.cancel(app, id);
                if (!tasks.update(next)) return "not_found";
                if ("pending".equals(status)) {
                    DialAlarm.schedule(app, id, atMs);
                }
                return null;
            }
            if (atMs <= System.currentTimeMillis() + 5_000L) {
                return "past_time";
            }
            String trimmedName = name == null ? "" : name.trim();
            String resolvedName = !trimmedName.isEmpty()
                    ? trimmedName : PhoneContacts.displayName(app, number);
            String id = UUID.randomUUID().toString();
            ScheduledDialStore.Task next = new ScheduledDialStore.Task(
                    id, number, resolvedName == null ? "" : resolvedName,
                    goal == null ? "" : goal.trim(),
                    opening == null ? "" : opening.trim(),
                    atMs, "pending", CallPolicy.normalizeSimSlot(simSlot));
            tasks.add(next);
            DialAlarm.schedule(app, id, atMs);
            return null;
        }
    }

    /** 停用或恢复预约外呼任务；恢复时若时间已过返回 false。 */
    public boolean toggleScheduledDialPaused(String id) {
        synchronized (dialTaskLock) {
            ScheduledDialStore.Task cur = tasks.get(id);
            if (cur == null) return false;
            if ("pending".equals(cur.status)) {
                DialAlarm.cancel(app, id);
                tasks.updateStatus(id, "paused");
                return true;
            }
            if ("paused".equals(cur.status)) {
                if (cur.atMs <= System.currentTimeMillis() + 5_000L) return false;
                tasks.updateStatus(id, "pending");
                DialAlarm.schedule(app, id, cur.atMs);
                return true;
            }
            return false;
        }
    }

    /** 取消预约外呼任务并移除系统闹钟。 */
    public void cancelScheduledDial(String id) {
        synchronized (dialTaskLock) {
            DialAlarm.cancel(app, id);
            tasks.updateStatus(id, "cancelled");
        }
    }

    /** 彻底删除预约外呼任务记录。 */
    public void deleteScheduledDial(String id) {
        synchronized (dialTaskLock) {
            DialAlarm.cancel(app, id);
            tasks.remove(id);
        }
    }

    /** 闹钟触发预约外呼：与删除、暂停、更新共用任务锁，避免并发覆盖或误拨已删除/暂停任务。 */
    public void fireScheduledDial(String id) {
        if (id == null || id.isEmpty()) return;
        ScheduledDialStore.Task snapshot;
        synchronized (dialTaskLock) {
            ScheduledDialStore.Task cur = tasks.get(id);
            if (cur == null || !"pending".equals(cur.status)) return;
            snapshot = cur;
        }
        boolean ok = false;
        try {
            JSONObject res = rpcDial(new JSONObject()
                    .put("number", snapshot.number)
                    .put("goal", snapshot.goal)
                    .put("opening", snapshot.opening)
                    .put("sim_slot", snapshot.simSlot)
                    .put("scheduled_task_id", snapshot.id));
            ok = res != null && res.optBoolean("ok", false);
        } catch (Exception ignored) {
            ok = false;
        }
        synchronized (dialTaskLock) {
            ScheduledDialStore.Task latest = tasks.get(id);
            if (latest != null && "pending".equals(latest.status)) {
                tasks.updateStatus(id, ok ? "fired" : "failed");
            }
        }
    }

    public List<CallPolicy.IncomingTaskRule> listIncomingTasks() {
        return incomingTasks.list();
    }

    public String saveIncomingTask(String existingId, String title, String rawNumber, String contactName,
                                 String triggerMode, String instruction, String opening,
                                 boolean enabled, boolean oneShot) {
        String num = rawNumber == null ? "" : rawNumber.trim();
        String norm = num.isEmpty() ? "" : CallPolicy.incomingNumber(num);
        if (norm == null) norm = num;
        boolean isEdit = existingId != null && !existingId.trim().isEmpty();
        CallPolicy.IncomingTaskRule cur = isEdit ? incomingTasks.get(existingId) : null;
        String trimmedName = contactName == null ? "" : contactName.trim();
        boolean numChanged = cur != null && !samePhoneNumber(cur.number, norm);
        String resolvedName;
        if (norm.isEmpty()) {
            resolvedName = (numChanged && trimmedName.equals(cur.contactName)) ? "" : trimmedName;
        } else if (trimmedName.isEmpty() || (numChanged && trimmedName.equals(cur.contactName))) {
            resolvedName = PhoneContacts.displayName(app, norm);
        } else {
            resolvedName = trimmedName;
        }
        String id = !isEdit ? UUID.randomUUID().toString() : existingId;
        CallPolicy.IncomingTaskRule rule = new CallPolicy.IncomingTaskRule(
                id, title, norm, resolvedName == null ? "" : resolvedName,
                triggerMode, instruction, opening, enabled, oneShot,
                enabled ? "active" : "paused", System.currentTimeMillis());
        if (isEdit) {
            if (!incomingTasks.update(rule)) incomingTasks.add(rule);
        } else {
            incomingTasks.add(rule);
        }
        return id;
    }

    public void toggleIncomingTask(String id, boolean enabled) {
        incomingTasks.setEnabled(id, enabled);
    }

    public void deleteIncomingTask(String id) {
        incomingTasks.remove(id);
    }

    static final class Tracked {
        final String id = UUID.randomUUID().toString();
        Call call;
        final long ringingSince = SystemClock.elapsedRealtime();
        Runnable timeoutRunnable = () -> { };
        Runnable watchdogRunnable = () -> { };
        volatile long aiStartedAtMs;
        volatile long greetingDoneAtMs;
        volatile long lastActivityAtMs;
        boolean aiPlanned;
        boolean answering;
        boolean answeredByAi;
        volatile boolean finished;
        boolean outgoing;
        volatile boolean takeover;
        String number;
        String expectedNumber;
        String name;
        String goal;
        String customOpening;
        String matchedTaskId;
        boolean matchedTaskOneShot;
        String taskKind = "";
        volatile boolean greetingConfigured;
        volatile boolean greetingSawAudio;
        volatile boolean greetingSawText;
        volatile boolean greetingAudioDone;
        volatile boolean greetingResponseDone;
        volatile boolean greetingTextCommitted;
        volatile boolean userHasSpoken;
        volatile String sentGreetingText = "";
        volatile String endReason;
        String lastVolcError;
        long startedAt;
        long pcmFramesSent;
        int pcmPeak;
        int assistantAudioFrames;
        long assistantAudioBytes;
        volatile JSONObject audioStats;
        VolcRealtimeSession pendingSession;
        private final JSONArray transcript = new JSONArray();
        private final StringBuilder pendingUser = new StringBuilder();
        private final StringBuilder pendingAssistant = new StringBuilder();
        private final Map<String, Integer> volcEvents = new LinkedHashMap<>();

        Tracked(Call call) {
            this.call = call;
            if (call != null && call.getDetails() != null && call.getDetails().getHandle() != null) {
                number = call.getDetails().getHandle().getSchemeSpecificPart();
                name = "";
            }
            startedAt = System.currentTimeMillis();
        }

        void attach(Call next) {
            this.call = next;
            if (next != null && next.getDetails() != null && next.getDetails().getHandle() != null) {
                String handleNum = next.getDetails().getHandle().getSchemeSpecificPart();
                if (handleNum != null && !handleNum.trim().isEmpty()) {
                    number = handleNum;
                }
            }
        }

        boolean shouldDropPostGreetingAudio() {
            return greetingConfigured && greetingAudioDone && !userHasSpoken;
        }

        boolean shouldDropPostGreetingText() {
            return greetingConfigured && greetingResponseDone && !userHasSpoken;
        }

        boolean shouldDropPostGreetingDone() {
            return greetingConfigured && greetingResponseDone && greetingTextCommitted && !userHasSpoken;
        }

        synchronized void clearPendingAssistant() {
            pendingAssistant.setLength(0);
        }

        synchronized void commitAssistantTranscript(String fullText) {
            String text = (fullText != null && !fullText.trim().isEmpty())
                    ? fullText.trim() : pendingAssistant.toString().trim();
            pendingAssistant.setLength(0);
            if (text.isEmpty()) return;
            // 首轮开场白已由 startAi 预先落盘，模型完整回传或接管中断前缀均不重复追加
            if (transcript.length() > 0) {
                JSONObject last = transcript.optJSONObject(transcript.length() - 1);
                if (last != null && CallPolicy.isDuplicateGreetingLine(
                        userHasSpoken, sentGreetingText,
                        last.optString("role"), last.optString("text"), text)) {
                    return;
                }
            }
            appendTranscriptLine("assistant", text);
        }

        synchronized void appendDelta(String role, String delta) {
            if (delta == null || delta.isEmpty()) return;
            StringBuilder sb = "user".equals(role) ? pendingUser : pendingAssistant;
            sb.append(delta);
        }

        synchronized void commitTranscript(String role, String fullText) {
            StringBuilder sb = "user".equals(role) ? pendingUser : pendingAssistant;
            String text = (fullText != null && !fullText.trim().isEmpty())
                    ? fullText.trim() : sb.toString().trim();
            sb.setLength(0);
            if (!text.isEmpty()) appendTranscriptLine(role, text);
        }

        synchronized void flushPendingTranscripts() {
            if (pendingUser.length() > 0) {
                String u = pendingUser.toString().trim();
                pendingUser.setLength(0);
                if (!u.isEmpty()) appendTranscriptLine("user", u);
            }
            if (pendingAssistant.length() > 0) {
                commitAssistantTranscript(null);
            }
        }

        private void appendTranscriptLine(String role, String text) {
            try {
                JSONObject line = new JSONObject();
                line.put("role", role);
                line.put("text", text);
                line.put("at", System.currentTimeMillis());
                transcript.put(line);
            } catch (Exception ignored) { }
        }

        synchronized void recordDownlinkFrame(int peak, long framesSent) {
            this.pcmFramesSent = framesSent;
            if (peak > this.pcmPeak) this.pcmPeak = peak;
        }

        synchronized void recordAssistantAudio(int bytes) {
            this.assistantAudioFrames++;
            this.assistantAudioBytes += bytes;
        }

        synchronized void recordVolcEvent(String type) {
            if (type == null || type.isEmpty()) return;
            Integer prev = volcEvents.get(type);
            volcEvents.put(type, prev == null ? 1 : prev + 1);
        }

        synchronized JSONArray transcriptJson() {
            JSONArray out = new JSONArray();
            for (int i = 0; i < transcript.length(); i++) {
                out.put(transcript.opt(i));
            }
            try {
                if (pendingUser.length() > 0) {
                    JSONObject u = new JSONObject();
                    u.put("role", "user");
                    u.put("text", pendingUser.toString().trim());
                    out.put(u);
                }
                if (pendingAssistant.length() > 0) {
                    JSONObject a = new JSONObject();
                    a.put("role", "assistant");
                    a.put("text", pendingAssistant.toString().trim());
                    out.put(a);
                }
            } catch (Exception ignored) { }
            return out;
        }

        synchronized JSONObject diagnosticsJson() throws Exception {
            JSONObject d = new JSONObject();
            d.put("pcm_frames_sent", pcmFramesSent);
            d.put("pcm_peak", pcmPeak);
            d.put("assistant_audio_frames", assistantAudioFrames);
            d.put("assistant_audio_bytes", assistantAudioBytes);
            if (lastVolcError != null && !lastVolcError.isEmpty()) d.put("last_volc_error", lastVolcError);
            if (!volcEvents.isEmpty()) {
                JSONObject ev = new JSONObject();
                for (Map.Entry<String, Integer> e : volcEvents.entrySet()) {
                    ev.put(e.getKey(), e.getValue());
                }
                d.put("volc_events", ev);
            }
            if (audioStats != null) d.put("audio_stats", audioStats);
            return d;
        }
    }

    private static final class AiSession {
        final Tracked tracked;
        final IBinder owner;
        final ShellBridge bridge;
        final VolcRealtimeSession session;
        final CallPcmBridge bridge_pcm;
        final TelecomMuteLease muteLease;
        final PhoneInCallService svc;
        final ParcelFileDescriptor down;
        final ParcelFileDescriptor up;

        AiSession(Tracked tracked, IBinder owner, ShellBridge bridge, VolcRealtimeSession session,
                  CallPcmBridge pcm, TelecomMuteLease lease, PhoneInCallService svc,
                  ParcelFileDescriptor down, ParcelFileDescriptor up) {
            this.tracked = tracked;
            this.owner = owner;
            this.bridge = bridge;
            this.session = session;
            this.bridge_pcm = pcm;
            this.muteLease = lease;
            this.svc = svc;
            this.down = down;
            this.up = up;
        }
    }

    private static final class AudioOwner extends Binder { }

    /** Holds weak reference to bound InCallService for RPC answer. */
    public static final class PhoneInCallServiceHolder {
        private static volatile PhoneInCallService svc;
        static void set(PhoneInCallService s) { svc = s; }
        static PhoneInCallService get() { return svc; }
    }
}