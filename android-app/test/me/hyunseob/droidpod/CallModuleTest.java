package me.hyunseob.droidpod;

import java.io.File;
import java.nio.file.Files;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import me.hyunseob.droidpod.calls.AnswerMode;
import me.hyunseob.droidpod.calls.CallCredentialCipher;
import me.hyunseob.droidpod.calls.CallPolicy;
import me.hyunseob.droidpod.calls.CallSummaryAckStore;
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
        testSummaryAckStore();
        testReplyRulesAndIncomingTaskMatching();
        testSummariesWaitAndStatusDetail();
        testCallWatchdogAndDigest();
        testContactNameMatching();
        testReleaseCheck();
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
        ZonedDateTime secPlain = DialScheduleTime.resolve("2099-01-01 12:00:45", now);
        Check.that(secPlain != null && secPlain.getSecond() == 45, "space datetime keeps seconds");
        ZonedDateTime secIso = DialScheduleTime.resolve("2099-01-01T12:00:45+08:00", now);
        Check.that(secIso != null && secIso.getSecond() == 45, "iso datetime keeps seconds");
        ZonedDateTime secZh = DialScheduleTime.resolve("明天 下午3点30分15秒", now);
        Check.that(secZh != null && secZh.getHour() == 15 && secZh.getMinute() == 30 && secZh.getSecond() == 15,
                "chinese datetime keeps seconds");
        ZonedDateTime secDefault = DialScheduleTime.resolve("2099-01-01 12:00", now);
        Check.that(secDefault != null && secDefault.getSecond() == 0, "default seconds is zero");
        Check.that(DialScheduleTime.resolve("2099-01-01 12:00:60", now) == null, "invalid seconds rejected");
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

    private static void testSummaryAckStore() throws Exception {
        File dir = Files.createTempDirectory("call-ack-test").toFile();
        try {
            CallSummaryAckStore store = new CallSummaryAckStore(dir);
            List<String> all = Arrays.asList("c1", "c2", "c3");
            Check.eq(Integer.valueOf(3), Integer.valueOf(store.countPending(all, s -> s)), "all pending initially");
            Check.eq(Arrays.asList("c1", "c2"), store.select(all, s -> s, true, 2), "unread fifo limit 2");
            Check.eq(Arrays.asList("c2", "c3"), store.select(all, s -> s, false, 2), "all recent limit 2");

            Check.eq(Integer.valueOf(2), Integer.valueOf(store.ack(Arrays.asList("c1", "c2", "c1", " "))), "ack deduped");
            Check.eq(Integer.valueOf(0), Integer.valueOf(store.ack(Collections.singletonList("c1"))), "re-ack is idempotent");
            Check.eq(Integer.valueOf(1), Integer.valueOf(store.countPending(all, s -> s)), "one pending left");
            Check.eq(Collections.singletonList("c3"), store.select(all, s -> s, true, 10), "only c3 unread");

            // 模拟重启后从磁盘重载已确认记录
            CallSummaryAckStore reloaded = new CallSummaryAckStore(dir);
            Check.that(reloaded.isAcked("c1") && reloaded.isAcked("c2") && !reloaded.isAcked("c3"),
                    "ack persisted across reload");

            // 验证长轮询等待与新摘要到达即时唤醒
            AtomicBoolean hasNew = new AtomicBoolean(false);
            Check.that(!reloaded.waitForUnread(40L, hasNew::get), "times out when still empty");
            Thread notifier = new Thread(() -> {
                try {
                    Thread.sleep(60L);
                } catch (InterruptedException ignored) {
                }
                hasNew.set(true);
                reloaded.notifyNewSummary();
            });
            long t0 = System.nanoTime();
            notifier.start();
            boolean woke = reloaded.waitForUnread(2000L, hasNew::get);
            long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
            notifier.join(1000L);
            Check.that(woke && elapsedMs < 1000L, "long-poll wakes immediately on new summary");
        } finally {
            File f = new File(dir, "call_summary_acked.txt");
            if (f.exists()) f.delete();
            dir.delete();
        }
    }

    private static void testReplyRulesAndIncomingTaskMatching() {
        CallPolicy.ReplyRules rules = new CallPolicy.ReplyRules(
                "请告知对方稍后回电",
                true, "放东门外卖柜",
                true, "放驿站",
                false, "直接挂断");
        String prompt = CallPolicy.systemPrompt("礼貌简洁", false, null, rules, "等顺丰来电说放保安室");
        Check.that(prompt.contains("等顺丰来电说放保安室"), "includes incoming task instruction");
        Check.that(prompt.contains("普通来电：请告知对方稍后回电"), "includes normal reply");
        Check.that(prompt.contains("放东门外卖柜"), "includes enabled delivery reply");
        Check.that(prompt.contains("放驿站"), "includes enabled courier reply");
        Check.that(!prompt.contains("直接挂断"), "omits disabled spam reply");

        CallPolicy.IncomingTaskRule wildcard = new CallPolicy.IncomingTaskRule(
                "w1", "通用留言", "", "", CallPolicy.IncomingTaskRule.TRIGGER_TIMEOUT,
                "问明来意", "", true, false, "active", 1L);
        CallPolicy.IncomingTaskRule pausedExact = new CallPolicy.IncomingTaskRule(
                "p1", "暂停任务", "13800138000", "张三", CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE,
                "不要命中", "", false, false, "paused", 2L);
        CallPolicy.IncomingTaskRule activeExact = new CallPolicy.IncomingTaskRule(
                "a1", "顺丰来电", "+86 138-0013-8000", "顺丰", CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE,
                "放保安室", "", true, true, "active", 3L);
        List<CallPolicy.IncomingTaskRule> list = Arrays.asList(wildcard, pausedExact, activeExact);
        CallPolicy.IncomingTaskRule hit = CallPolicy.matchIncomingTask(list, "13800138000");
        Check.that(hit != null && "a1".equals(hit.id), "exact mainland number match beats wildcard and skips paused");
        CallPolicy.IncomingTaskRule fallback = CallPolicy.matchIncomingTask(list, "13912345678");
        Check.that(fallback != null && "w1".equals(fallback.id), "falls back to wildcard incoming task");
        // 历史遗留「有联系人名但号码为空」的脏规则绝不充当通配规则误伤陌生来电
        CallPolicy.IncomingTaskRule legacyUnresolved = new CallPolicy.IncomingTaskRule(
                "bad1", "旧脏规则", "", "王五", CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE,
                "专项开场白", "", true, true, "active", 4L);
        Check.that(CallPolicy.matchIncomingTask(Arrays.asList(legacyUnresolved), "13912345678") == null,
                "legacy named rule with empty number never matches stranger");

        Check.eq(0, CallPolicy.normalizeSimSlot(-1), "negative sim slot normalizes to default");
        Check.eq(0, CallPolicy.normalizeSimSlot(3), "out-of-range sim slot normalizes to default");
        Check.eq(1, CallPolicy.resolveEffectiveSimSlot(1, 2), "explicit sim slot beats default");
        Check.eq(2, CallPolicy.resolveEffectiveSimSlot(0, 2), "unspecified sim slot falls back to default");
        Check.eq(0, CallPolicy.resolveEffectiveSimSlot(0, 0), "both default stays system default");
    }

    private static void testSummariesWaitAndStatusDetail() {
        // 带 ack_ids 默认不再等待 wait_ms（除非显式 wait_after_ack=true）
        Check.that(!CallPolicy.shouldWaitForSummaries(true, 20_000L, 5, false),
                "ack_ids skips long-poll wait by default");
        Check.that(CallPolicy.shouldWaitForSummaries(true, 20_000L, 5, true),
                "wait_after_ack=true explicitly allows wait after ack");
        Check.that(CallPolicy.shouldWaitForSummaries(true, 20_000L, 0, false),
                "unread poll without ack_ids waits up to wait_ms");
        Check.that(!CallPolicy.shouldWaitForSummaries(false, 20_000L, 0, false),
                "unread_only=false never waits");
        Check.that(!CallPolicy.shouldWaitForSummaries(true, 0L, 0, false),
                "wait_ms=0 never waits");

        // call_status detail 字段：全部就绪返回空串，缺项清晰写明
        Check.eq("", CallPolicy.buildStatusDetail(true, true, true, true, true, true, true, "", ""),
                "ready status returns empty detail string");
        String missing = CallPolicy.buildStatusDetail(true, false, true, true, false, false, false, "", "no_audio");
        Check.that(missing.contains("phone_permissions") && missing.contains("companion_permission")
                        && missing.contains("volc_credentials") && missing.contains("call_audio_unverified")
                        && missing.contains("no_audio"),
                "missing prerequisites listed clearly in detail: " + missing);
        Check.eq("missing: ai_call_disabled", CallPolicy.buildStatusDetail(false, true, true, true, true, true, true, "", ""),
                "disabled call companion reports missing: ai_call_disabled");

        // 开场白不重复指令校验
        String prompt = CallPolicy.systemPrompt("", false, null);
        Check.that(prompt.contains("严禁重复开场白"), "system prompt forbids repeating greeting");

        // 开场白逐字稿去重（完整回传与人工接管截断前缀）
        String greet = "你好，请问有什么可以帮你？";
        Check.that(CallPolicy.isDuplicateGreetingLine(false, greet, "assistant", greet, greet),
                "exact greeting repeat dropped");
        Check.that(CallPolicy.isDuplicateGreetingLine(false, greet, "assistant", greet, "你好，请问有什么"),
                "truncated greeting prefix on takeover dropped");
        Check.that(!CallPolicy.isDuplicateGreetingLine(false, greet, "assistant", greet, "好的，我记下了。"),
                "distinct assistant reply preserved");
        Check.that(!CallPolicy.isDuplicateGreetingLine(true, greet, "assistant", greet, greet),
                "repeat after user spoke preserved");
        Check.that(!CallPolicy.isDuplicateGreetingLine(false, greet, "user", greet, greet),
                "assistant line after user line preserved");

        // 机主手动接听/拒接/未接普通来电（AI 未参与）不写入 AI 通话记录与摘要
        Check.that(!CallPolicy.shouldRecordCallHistory(false, false, false, false),
                "manual answered incoming call skipped");
        Check.that(CallPolicy.shouldRecordCallHistory(false, true, false, false),
                "ai answered call recorded");
        Check.that(CallPolicy.shouldRecordCallHistory(true, false, false, false),
                "outgoing call recorded");
        Check.that(CallPolicy.shouldRecordCallHistory(false, false, true, false),
                "call with started ai session recorded");
        Check.that(CallPolicy.shouldRecordCallHistory(false, false, false, true),
                "call with transcript recorded");
    }

    private static void testCallWatchdogAndDigest() {
        long start = 1_000L;
        // 正常刚接通未超时
        Check.that(CallPolicy.evaluateWatchdog(start + 10_000L, start, start + 3_000L, start + 3_000L, false, true) == null,
                "active greeting wait does not timeout");
        // 开场白播完 25s 仍无声 -> no_speech_timeout
        Check.eq("no_speech_timeout",
                CallPolicy.evaluateWatchdog(start + 28_000L, start, start + 3_000L, start + 3_000L, false, true),
                "no speech 25s after greeting triggers timeout");
        // 未收到开场白完成事件 35s 兜底 -> no_speech_timeout
        Check.eq("no_speech_timeout",
                CallPolicy.evaluateWatchdog(start + 35_000L, start, 0L, start + 5_000L, false, false),
                "no speech fallback 35s triggers timeout");
        // 对话开始后静默 45s -> idle_timeout
        Check.eq("idle_timeout",
                CallPolicy.evaluateWatchdog(start + 60_000L, start, start + 3_000L, start + 15_000L, true, true),
                "idle 45s after user spoke triggers timeout");
        // 达到最长通话时长 5min -> max_duration_timeout
        Check.eq("max_duration_timeout",
                CallPolicy.evaluateWatchdog(start + 300_000L, start, start + 3_000L, start + 295_000L, true, true),
                "max duration triggers timeout");

        CallPolicy.CallDigest d = CallPolicy.buildCallDigest(
                "incoming", 32, "等快递", "disconnected", false,
                Arrays.asList("你好，快递放东门丰巢了，取件码是 8-2-1043", "有问题下午3点30分打我手机13800138000"),
                Collections.singletonList("好的，我记下了。"));
        Check.eq("completed", d.outcome, "digest outcome completed");
        Check.that(d.pickupCodes.contains("8-2-1043"), "pickup code extracted: " + d.pickupCodes);
        Check.that(d.times.contains("下午3点30分"), "time extracted: " + d.times);
        Check.that(d.phoneNumbers.contains("13800138000"), "phone extracted: " + d.phoneNumbers);
        Check.that(!d.brief.isEmpty() && d.brief.length() <= 140 && d.brief.contains("来电 32s"),
                "digest brief bounded and readable: " + d.brief);

        CallPolicy.CallDigest t = CallPolicy.buildCallDigest(
                "outgoing", 12, "确认上门", "user_takeover", true,
                Collections.emptyList(), Collections.singletonList("您好"));
        Check.eq("user_takeover", t.outcome, "takeover outcome preserved");
        Check.that(t.brief.contains("人工接管"), "takeover labeled in brief");

        CallPolicy.CallDigest ns = CallPolicy.buildCallDigest(
                "incoming", 28, "", "no_speech_timeout", false,
                Collections.emptyList(), Collections.singletonList("您好"));
        Check.eq("no_speech_timeout", ns.outcome, "no_speech_timeout preserved");
        Check.that(ns.brief.contains("对方无声自动挂断"), "no speech timeout labeled in brief");
    }

    private static void testContactNameMatching() {
        Check.eq("5678", CallPolicy.phoneTail("13812345678"), "tail of 11-digit mobile");
        Check.eq("1234", CallPolicy.phoneTail("+86-138-0000-1234"), "tail ignores separators");
        Check.eq("86", CallPolicy.phoneTail("86"), "short tail preserved");

        CallPolicy.PinyinEncoder stubPinyin = text -> {
            if (text == null) return "";
            return text.replace("张", "zhang")
                    .replace("三", "san")
                    .replace("珊", "shan")
                    .replace("山", "shan")
                    .replace("李", "li")
                    .replace("四", "si")
                    .replace("思", "si")
                    .replace("小", "xiao")
                    .replace("王", "wang")
                    .replace("汪", "wang")
                    .replace("老", "lao");
        };

        List<CallPolicy.ContactCandidate> book = Arrays.asList(
                new CallPolicy.ContactCandidate("张三", "13800001111"),
                new CallPolicy.ContactCandidate("张三", "+8613800001111"),
                new CallPolicy.ContactCandidate("李四", "13800002222"),
                new CallPolicy.ContactCandidate("小王", "13800003333"),
                new CallPolicy.ContactCandidate("老王", "13800004444")
        );

        // 1) 精确匹配 + 同号去重 -> 唯一命中
        CallPolicy.ContactMatchResult r1 = CallPolicy.matchContactByName("张三", book, stubPinyin);
        Check.eq(CallPolicy.ContactMatchResult.Status.UNIQUE, r1.status, "exact match deduped to unique");
        Check.eq("13800001111", r1.unique.number, "exact match number");

        // 2) 同音字匹配（李思 -> 李四）
        CallPolicy.ContactMatchResult r2 = CallPolicy.matchContactByName("李思", book, stubPinyin);
        Check.eq(CallPolicy.ContactMatchResult.Status.UNIQUE, r2.status, "exact pinyin homophone match");
        Check.eq("李四", r2.unique.name, "homophone resolved to 李四");

        // 3) 模糊音匹配（张珊 -> 张三，sh->s）
        CallPolicy.ContactMatchResult r3 = CallPolicy.matchContactByName("张珊", book, stubPinyin);
        Check.eq(CallPolicy.ContactMatchResult.Status.UNIQUE, r3.status, "fuzzy pinyin match");
        Check.eq("张三", r3.unique.name, "fuzzy pinyin resolved to 张三");

        // 4) 同音字命中多个不同号码 -> ambiguous_contact
        List<CallPolicy.ContactCandidate> dupSameName = Arrays.asList(
                new CallPolicy.ContactCandidate("张三", "13800001111"),
                new CallPolicy.ContactCandidate("张三", "13800009999")
        );
        CallPolicy.ContactMatchResult r4 = CallPolicy.matchContactByName("张三", dupSameName, stubPinyin);
        Check.eq(CallPolicy.ContactMatchResult.Status.AMBIGUOUS, r4.status, "same name hits 2 distinct numbers");
        Check.eq(Integer.valueOf(2), Integer.valueOf(r4.candidates.size()), "returns 2 candidates");
        Check.eq("1111", r4.candidates.get(0).tail, "first candidate tail");
        Check.eq("9999", r4.candidates.get(1).tail, "second candidate tail");

        // 5) 精确拼音优先于模糊音（{张三, 张山} 中搜“张珊”优先命中同音“张山”）
        List<CallPolicy.ContactCandidate> dupBook = Arrays.asList(
                new CallPolicy.ContactCandidate("张三", "13800001111"),
                new CallPolicy.ContactCandidate("张山", "13800009999")
        );
        CallPolicy.ContactMatchResult r4b = CallPolicy.matchContactByName("张珊", dupBook, stubPinyin);
        Check.eq(CallPolicy.ContactMatchResult.Status.UNIQUE, r4b.status, "exact pinyin beats fuzzy");
        Check.eq("张山", r4b.unique.name, "homophone 张山 wins over fuzzy 张三");

        // 6) 精确名称优先于同音（搜“张山”只命中“张山”）
        CallPolicy.ContactMatchResult r5 = CallPolicy.matchContactByName("张山", dupBook, stubPinyin);
        Check.eq(CallPolicy.ContactMatchResult.Status.UNIQUE, r5.status, "exact beats fuzzy");
        Check.eq("13800009999", r5.unique.number, "exact target dialed");

        // 6) 查不到 -> NOT_FOUND
        CallPolicy.ContactMatchResult r6 = CallPolicy.matchContactByName("不存在的人", book, stubPinyin);
        Check.eq(CallPolicy.ContactMatchResult.Status.NOT_FOUND, r6.status, "unknown contact not found");
        Check.that(r6.candidates.isEmpty(), "empty candidates on not found");
    }

    private static void testReleaseCheck() {
        Check.that(ReleaseCheck.isNewer("1.4.0", "v1.5.0"), "1.5.0 > 1.4.0");
        Check.that(ReleaseCheck.isNewer("1.9.0", "1.10.0"), "1.10.0 > 1.9.0");
        Check.that(!ReleaseCheck.isNewer("1.5.0", "v1.5.0"), "same version is not newer");
        Check.that(!ReleaseCheck.isNewer("1.5.1", "v1.5.0"), "older version is not newer");

        String sample = "{\"tag_name\":\"v1.5.0\",\"html_url\":\"https://github.com/yangzhanyu1994/AgentHand/releases/tag/v1.5.0\","
                + "\"assets\":[{\"browser_download_url\":\"https://github.com/yangzhanyu1994/AgentHand/releases/download/v1.5.0/AgentHand-v1.5.0.apk\"}]}";
        ReleaseCheck.ReleaseInfo info = ReleaseCheck.parseLatestReleaseJson(sample);
        Check.that(info != null && "1.5.0".equals(info.version), "parses version from tag_name");
        Check.that(info != null && info.downloadUrl.endsWith("AgentHand-v1.5.0.apk"), "picks apk download url");

        // 自动检查更新周期控制
        long interval = ReleaseCheck.AUTO_CHECK_INTERVAL_MS;
        Check.that(ReleaseCheck.shouldAutoCheck(1_000_000L, 0L, interval), "first check runs immediately");
        Check.that(!ReleaseCheck.shouldAutoCheck(1_000_000L, 900_000L, interval), "skips inside interval");
        Check.that(ReleaseCheck.shouldAutoCheck(interval + 1_000L, 1_000L, interval), "runs after interval");
        Check.that(ReleaseCheck.shouldAutoCheck(500L, 1_000L, interval), "runs on clock rollback");
    }
}
