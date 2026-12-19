package me.hyunseob.droidpod;

import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.HashSet;
import java.util.Set;
import me.hyunseob.droidpod.calls.AnswerMode;
import me.hyunseob.droidpod.calls.CallCredentialCipher;
import me.hyunseob.droidpod.calls.CallPolicy;
import me.hyunseob.droidpod.calls.CallTelecomCommandOutcome;
import me.hyunseob.droidpod.calls.ContactLookup;
import me.hyunseob.droidpod.calls.DialScheduleTime;
import me.hyunseob.droidpod.calls.TelecomMuteLease;
import me.hyunseob.droidpod.calls.VolcRealtimeCredentials;
import me.hyunseob.droidpod.calls.VolcRealtimeProtocol;

public final class CallModuleTest {
    public static void run() throws Exception {
        testPolicy();
        testMuteLease();
        testSchedule();
        testCipher();
        testCredentials();
        testProtocol();
        testTelecomOutcome();
        testTelecomCommandAllowlist();
        testSystemPromptDirection();
        testHandshakeStatusParsing();
    }

    private static void testPolicy() {
        Check.eq("+8613813800000", CallPolicy.incomingMatchKey("+8613813800000"), "match key");
        Check.eq(CallPolicy.IncomingAiPlan.IMMEDIATE, CallPolicy.incomingAiPlan(
                AnswerMode.ALL, "10086", true, true, false, Set.of(), 15, 0L,
                ContactLookup.READABLE_NONE), "ALL answers immediately");
        Check.eq(CallPolicy.IncomingAiPlan.NEVER, CallPolicy.incomingAiPlan(
                AnswerMode.OFF, "10086", true, true, false, Set.of(), 15, 0L,
                ContactLookup.READABLE_NONE), "OFF never answers");
        Set<String> selected = new HashSet<>();
        selected.add("10086");
        Check.eq(CallPolicy.IncomingAiPlan.IMMEDIATE, CallPolicy.incomingAiPlan(
                AnswerMode.SELECTED_CONTACTS, "10086", true, true, false, selected, 15, 0L,
                ContactLookup.READABLE_NONE), "SELECTED answers listed number");
        Check.eq(CallPolicy.IncomingAiPlan.NEVER, CallPolicy.incomingAiPlan(
                AnswerMode.SELECTED_CONTACTS, "10010", true, true, false, selected, 15, 0L,
                ContactLookup.READABLE_NONE), "SELECTED skips unlisted");
        Check.eq(CallPolicy.IncomingAiPlan.AFTER_RING_TIMEOUT, CallPolicy.incomingAiPlan(
                AnswerMode.TIMEOUT, "10086", true, true, false, Set.of(), 20, 5_000L,
                ContactLookup.READABLE_NONE), "TIMEOUT waits");
        Check.eq(CallPolicy.IncomingAiPlan.IMMEDIATE, CallPolicy.incomingAiPlan(
                AnswerMode.TIMEOUT, "10086", true, true, false, Set.of(), 20, 20_000L,
                ContactLookup.READABLE_NONE), "TIMEOUT answers at N seconds");
        Check.eq(CallPolicy.IncomingAiPlan.NEVER, CallPolicy.incomingAiPlan(
                AnswerMode.ALL, "10086", false, true, false, Set.of(), 15, 0L,
                ContactLookup.READABLE_NONE), "no credentials");
        Check.eq(Integer.valueOf(CallPolicy.MIN_RING_TIMEOUT_SECONDS),
                Integer.valueOf(CallPolicy.clampRingTimeoutSeconds(2)), "clamp low");
        Check.eq(Integer.valueOf(CallPolicy.MAX_RING_TIMEOUT_SECONDS),
                Integer.valueOf(CallPolicy.clampRingTimeoutSeconds(999)), "clamp high");
        Check.eq(Long.valueOf(25_000L), Long.valueOf(CallPolicy.ringTimeoutMs(25)), "configurable N");
        Check.eq("allow", CallPolicy.previousAppOpMode("Uid mode: MANAGE_ONGOING_CALLS: allow"), "appop");
    }

    private static void testMuteLease() {
        TelecomMuteLease lease = TelecomMuteLease.fromBaseline(Boolean.FALSE, Boolean.FALSE);
        Check.that(lease != null && lease.needsMuteRequest(), "lease needs mute");
        lease.markMuteRequested();
        Check.that(!lease.observeTelecomMute(true), "ack mute");
        Check.that(lease.isConfirmed(Boolean.TRUE, Boolean.TRUE), "confirmed");
        Check.that(lease.observeTelecomMute(false), "user unmute is takeover");
        Check.that(lease.relinquished(), "relinquished");
        Check.eq(TelecomMuteLease.Release.VERIFY_OVERRIDE, lease.beginRelease(true), "release after takeover");

        TelecomMuteLease keep = TelecomMuteLease.fromBaseline(Boolean.FALSE, Boolean.FALSE);
        keep.markMuteRequested();
        keep.observeTelecomMute(true);
        Check.eq(TelecomMuteLease.Release.REQUEST_UNMUTE, keep.beginRelease(true), "AI release unmutes");
    }

    private static void testSchedule() {
        ZonedDateTime now = ZonedDateTime.of(2026, 6, 1, 10, 0, 0, 0, ZoneId.of("Asia/Shanghai"));
        ZonedDateTime t = DialScheduleTime.resolve("明天 下午3点30分", now);
        Check.that(t != null && t.getHour() == 15 && t.getMinute() == 30 && t.getDayOfMonth() == 2,
                "tomorrow afternoon");
        Check.that(DialScheduleTime.resolve("今天 上午9点", now) == null, "past time rejected");
        long ms = DialScheduleTime.resolveEpochMs("2099-01-01 12:00", ZoneId.of("UTC"));
        Check.that(ms > 0L, "iso-like schedule");
    }

    private static void testCipher() throws Exception {
        byte[] key = new byte[32];
        for (int i = 0; i < 32; i++) key[i] = (byte) i;
        CallCredentialCipher c = new CallCredentialCipher(key);
        String enc = c.encryptToBase64("secret-token");
        Check.that(!enc.contains("secret-token"), "ciphertext hides secret");
        Check.eq("secret-token", c.decryptFromBase64(enc), "roundtrip");
        boolean failed = false;
        try {
            c.decryptFromBase64(enc.substring(0, enc.length() - 2) + "AA");
        } catch (Exception e) {
            failed = true;
        }
        Check.that(failed, "tamper rejected");
    }

    private static void testCredentials() {
        Check.that(new VolcRealtimeCredentials("test-key-123", "", "").valid(), "api key");
        Check.that(new VolcRealtimeCredentials("", "app", "access").valid(), "app+access");
        Check.that(!new VolcRealtimeCredentials("", "", "").valid(), "empty");
        Check.that(new VolcRealtimeCredentials("test-key-123", "", "").headers().containsKey("X-Api-Key"),
                "api key header");
        Check.that(new VolcRealtimeCredentials("", "appid", "access").headers().containsKey("X-Api-App-Id"),
                "app id header");
    }

    private static void testProtocol() {
        String created = VolcRealtimeProtocol.create("e1", "hello", "zh_female_vv_jupiter_bigtts");
        Check.that(created.contains("\"type\":\"session.create\""), "create type");
        Check.that(created.contains("\"model\":\"1.2.6.1\""), "model");
        Check.that(created.contains("\"rate\":16000") && created.contains("\"rate\":24000"), "pcm rates");
        Check.that(created.contains("zh_female_vv_jupiter_bigtts"), "speaker");
        byte[] pcm = new byte[] {1, 0, 2, 0};
        String audio = VolcRealtimeProtocol.audio("e2", pcm, pcm.length);
        VolcRealtimeProtocol.Frame af = VolcRealtimeProtocol.parse(audio);
        Check.that(af != null && "input_audio_buffer.append".equals(af.type), "audio frame");
        VolcRealtimeProtocol.Frame createdFrame = VolcRealtimeProtocol.parse(
                "{\"type\":\"session.created\",\"event_id\":\"e1\"}");
        Check.that(createdFrame != null && VolcRealtimeProtocol.SESSION_CREATED.equals(createdFrame.type),
                "parse created");
        String deltaB64 = java.util.Base64.getEncoder().encodeToString(pcm);
        VolcRealtimeProtocol.Frame audioOut = VolcRealtimeProtocol.parse(
                "{\"type\":\"response.output_audio.delta\",\"delta\":\"" + deltaB64 + "\"}");
        byte[] decoded = VolcRealtimeProtocol.pcm(audioOut);
        Check.that(decoded != null && decoded.length == 4 && decoded[0] == 1, "pcm decode");
        VolcRealtimeProtocol.Frame err = VolcRealtimeProtocol.parse(
                "{\"type\":\"error\",\"error\":{\"code\":401}}");
        Check.that(err != null && err.errorCode != null && err.errorCode == 401L, "error code");
        Check.that(VolcRealtimeProtocol.parse("not-json") == null, "reject garbage");
        Check.that(VolcRealtimeProtocol.greeting("e3", "你好").contains("speech_text_buffer.commit"),
                "greeting");
        VolcRealtimeProtocol.Frame trDelta = VolcRealtimeProtocol.parse(
                "{\"type\":\"response.output_audio_transcript.delta\",\"delta\":\"你好\"}");
        Check.that(trDelta != null
                && VolcRealtimeProtocol.OUTPUT_AUDIO_TRANSCRIPT_DELTA.equals(trDelta.type)
                && "你好".equals(trDelta.delta), "audio transcript delta");
    }

    private static void testTelecomOutcome() {
        Check.eq(CallTelecomCommandOutcome.OK, CallTelecomCommandOutcome.classify(0, ""), "ok");
        Check.eq(CallTelecomCommandOutcome.SHELL_APP_OPS_DENIED, CallTelecomCommandOutcome.classify(
                1, "java.lang.SecurityException: uid 2000 does not have android.permission.MANAGE_APP_OPS_MODES"),
                "appops denied");
        Check.eq(CallTelecomCommandOutcome.FAILED, CallTelecomCommandOutcome.classify(1, "error: nope"),
                "failed");
    }

    private static void testTelecomCommandAllowlist() {
        String[] getCmd = CallPolicy.buildCallTelecomCommand(
                CallPolicy.TELECOM_OP_GET_APPOP, 0, "me.hyunseob.droidpod", "");
        Check.that(getCmd != null && getCmd.length == 7 && "get".equals(getCmd[2])
                && "MANAGE_ONGOING_CALLS".equals(getCmd[6]), "get appop allowed");
        String[] setCmd = CallPolicy.buildCallTelecomCommand(
                CallPolicy.TELECOM_OP_SET_APPOP, 0, "me.hyunseob.droidpod", "allow");
        Check.that(setCmd != null && setCmd.length == 8 && "allow".equals(setCmd[7]), "set appop allowed");
        String[] compCmd = CallPolicy.buildCallTelecomCommand(
                CallPolicy.TELECOM_OP_SET_COMPANION, 0, "me.hyunseob.droidpod", "1");
        Check.that(compCmd != null && compCmd.length == 5 && "1".equals(compCmd[4]), "companion allowed");
        Check.that(CallPolicy.buildCallTelecomCommand(
                CallPolicy.TELECOM_OP_SET_APPOP, 0, "me.hyunseob.droidpod", "allow; id") == null,
                "reject injected mode");
        Check.that(CallPolicy.buildCallTelecomCommand(
                CallPolicy.TELECOM_OP_GET_APPOP, 0, "a.b; rm -rf /", "") == null,
                "reject injected package");
        Check.that(CallPolicy.buildCallTelecomCommand(
                CallPolicy.TELECOM_OP_GET_APPOP, 0, " ", "") == null,
                "reject blank package");
        Check.that(CallPolicy.buildCallTelecomCommand(
                CallPolicy.TELECOM_OP_GET_APPOP, -1, "me.hyunseob.droidpod", "") == null,
                "reject negative user");
        Check.that(CallPolicy.buildCallTelecomCommand(
                CallPolicy.TELECOM_OP_SET_COMPANION, 0, "me.hyunseob.droidpod", "2") == null,
                "reject invalid companion arg");
        Check.that(CallPolicy.buildCallTelecomCommand(
                99, 0, "me.hyunseob.droidpod", "") == null,
                "reject unknown op");
    }

    private static void testSystemPromptDirection() {
        String out = CallPolicy.systemPrompt("", true, "确认快递时间");
        Check.that(out.contains("本次拨打目标：确认快递时间"), "outgoing prompt carries goal");
        String in = CallPolicy.systemPrompt("", false, "不应出现");
        Check.that(in.contains("仅代接电话并记下可转告的简短留言"), "incoming prompt uses incoming text");
    }

    private static void testHandshakeStatusParsing() {
        Check.eq(Long.valueOf(401L), VolcRealtimeProtocol.parseHandshakeHttpStatus("handshake HTTP/1.1 401 Unauthorized"), "401");
        Check.eq(Long.valueOf(403L), VolcRealtimeProtocol.parseHandshakeHttpStatus("handshake HTTP/1.1 403 Forbidden"), "403");
        Check.eq(Long.valueOf(429L), VolcRealtimeProtocol.parseHandshakeHttpStatus("handshake HTTP/1.1 429 Too Many Requests"), "429");
        Check.eq(Long.valueOf(502L), VolcRealtimeProtocol.parseHandshakeHttpStatus("handshake HTTP/2 502 Bad Gateway"), "502");
        Check.eq(null, VolcRealtimeProtocol.parseHandshakeHttpStatus(null), "null");
        Check.eq(null, VolcRealtimeProtocol.parseHandshakeHttpStatus("connection reset"), "no http");
    }
}
