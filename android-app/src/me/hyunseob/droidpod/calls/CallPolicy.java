package me.hyunseob.droidpod.calls;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Pure policy for AI answering modes, number normalization, and Volc prompts. */
public final class CallPolicy {
    private CallPolicy() {}

    public static final int TELECOM_OP_GET_APPOP = 1;
    public static final int TELECOM_OP_SET_APPOP = 2;
    public static final int TELECOM_OP_SET_COMPANION = 3;

    public static final int SIM_SLOT_DEFAULT = 0;
    public static final int SIM_SLOT_1 = 1;
    public static final int SIM_SLOT_2 = 2;

    public static final int MIN_RING_TIMEOUT_SECONDS = 3;
    public static final int MAX_RING_TIMEOUT_SECONDS = 120;
    public static final int DEFAULT_RING_TIMEOUT_SECONDS = 15;
    public static final int MAX_ALLOWED_NUMBERS = 100;
    public static final int MAX_GREETING_CHARS = 180;
    public static final int MAX_PROMPT_CHARS = 1200;

    public static final long CALL_NO_SPEECH_AFTER_GREETING_MS = 25_000L;
    public static final long CALL_NO_SPEECH_FALLBACK_MS = 35_000L;
    public static final long CALL_IDLE_TIMEOUT_MS = 45_000L;
    public static final long CALL_MAX_DURATION_MS = 300_000L;

    private static final Pattern DIGEST_CODE_PATTERN = Pattern.compile(
            "(?:取件码|提取码|提货码|验证码|核销码|单号|快递码|取餐码)[是为：:\\s]*([A-Za-z0-9][A-Za-z0-9\\-]{2,15})");
    private static final Pattern DIGEST_TIME_PATTERN = Pattern.compile(
            "(?:(?:今天|明天|后天)\\s*)?(?:上午|下午|晚上|中午|凌晨)?\\s*(?:\\d{1,2}\\s*[:点时]\\s*\\d{0,2}\\s*分?|\\d{1,2}\\s*(?:分钟|小时)(?:后|左右|内)|半小时(?:后|内))");
    private static final Pattern DIGEST_PHONE_PATTERN = Pattern.compile(
            "(?<!\\d)(1[3-9]\\d{9}|0\\d{2,3}-?\\d{7,8})(?!\\d)");
    public static final long AUTO_ANSWER_WINDOW_MS = 28_000L;

    public enum IncomingAiPlan { IMMEDIATE, AFTER_RING_TIMEOUT, NEVER }

    private static final Pattern DISPLAY_NUMBER = Pattern.compile("[+0-9 ().-]{3,35}");
    private static final Pattern DIAL_NUMBER = Pattern.compile("\\+?[0-9]{7,15}");
    private static final Pattern INCOMING_NUMBER = Pattern.compile("\\+?[0-9]{3,15}");
    private static final Pattern SPACES = Pattern.compile("[ ().-]");
    private static final Pattern MAINLAND_MOBILE = Pattern.compile("(?:(?:\\+|00)86)?(1[3-9][0-9]{9})");
    private static final Pattern MAINLAND_LANDLINE =
            Pattern.compile("(?:0|(?:\\+|00)86)((?:10|2[0-9]|[3-9][0-9]{2})[0-9]{7,8})");
    private static final Pattern SAFE_PACKAGE_NAME = Pattern.compile("[a-zA-Z0-9._]{1,128}");
    private static final Pattern SAFE_APP_OP_SET_MODE = Pattern.compile("allow|ignore|deny|default|foreground");
    private static final Pattern APP_OP_MODE = Pattern.compile(
            "^\\s*(?:Uid mode: )?MANAGE_ONGOING_CALLS:\\s*(allow|ignore|deny|default|foreground|errored)(?:[;\\s].*)?$");

    public static String normalized(String value) {
        if (value == null) return null;
        String trimmed = value.trim();
        if (!DISPLAY_NUMBER.matcher(trimmed).matches()) return null;
        return SPACES.matcher(trimmed).replaceAll("");
    }

    public static String outgoingNumber(String value) {
        String n = normalized(value);
        return n != null && DIAL_NUMBER.matcher(n).matches() ? n : null;
    }

    public static String incomingNumber(String value) {
        String n = normalized(value);
        return n != null && INCOMING_NUMBER.matcher(n).matches() ? n : null;
    }

    /** Country-code equivalence for mainland mobile/landline only. */
    public static String incomingMatchKey(String value) {
        String normalized = incomingNumber(value);
        if (normalized == null) return null;
        Matcher m = MAINLAND_MOBILE.matcher(normalized);
        if (m.matches()) return "+86" + m.group(1);
        m = MAINLAND_LANDLINE.matcher(normalized);
        if (m.matches()) return "+86" + m.group(1);
        return normalized;
    }

    public static boolean numberInSet(String number, Set<String> allowed) {
        String key = incomingMatchKey(number);
        if (key == null) return false;
        for (String entry : allowed) {
            if (key.equals(incomingMatchKey(entry))) return true;
        }
        return false;
    }

    public static int clampRingTimeoutSeconds(int seconds) {
        if (seconds < MIN_RING_TIMEOUT_SECONDS) return MIN_RING_TIMEOUT_SECONDS;
        if (seconds > MAX_RING_TIMEOUT_SECONDS) return MAX_RING_TIMEOUT_SECONDS;
        return seconds;
    }

    /** 将外部传入的 SIM 卡槽收敛到合法范围：0=跟随默认，1=卡1，2=卡2。 */
    public static int normalizeSimSlot(int slot) {
        if (slot == SIM_SLOT_1 || slot == SIM_SLOT_2) return slot;
        return SIM_SLOT_DEFAULT;
    }

    /** 计算本次拨号生效卡槽：指定了 1/2 则优先使用指定卡，否则回退至全局默认卡。 */
    public static int resolveEffectiveSimSlot(int requestedSlot, int defaultSlot) {
        int req = normalizeSimSlot(requestedSlot);
        if (req != SIM_SLOT_DEFAULT) return req;
        return normalizeSimSlot(defaultSlot);
    }

    public static long ringTimeoutMs(int configuredSeconds) {
        return (long) clampRingTimeoutSeconds(configuredSeconds) * 1000L;
    }

    /**
     * Maps the four user-facing modes to when AI may take a call.
     *
     * ALL: answer every incoming call once credentials/audio are ready.
     * SELECTED_CONTACTS: only numbers in the allowlist (or hidden when allowHidden).
     * TIMEOUT: ring for N seconds, then AI answers if still ringing.
     * OFF: never auto-answer (remote answer/hangup tools may still apply).
     */
    public static IncomingAiPlan incomingAiPlan(
            AnswerMode mode,
            String number,
            boolean credentialsReady,
            boolean audioVerified,
            boolean allowHidden,
            Set<String> selectedNumbers,
            int ringTimeoutSeconds,
            long ringMs,
            ContactLookup contacts
    ) {
        if (mode == AnswerMode.OFF || !credentialsReady || !audioVerified) {
            return IncomingAiPlan.NEVER;
        }
        if (mode == AnswerMode.ALL) {
            if (number == null && !allowHidden) return IncomingAiPlan.NEVER;
            return IncomingAiPlan.IMMEDIATE;
        }
        if (mode == AnswerMode.SELECTED_CONTACTS) {
            if (number == null) return IncomingAiPlan.NEVER;
            if (!selectedNumbers.isEmpty() && numberInSet(number, selectedNumbers)) {
                return IncomingAiPlan.IMMEDIATE;
            }
            return IncomingAiPlan.NEVER;
        }
        if (mode == AnswerMode.TIMEOUT) {
            if (number == null && !allowHidden) return IncomingAiPlan.NEVER;
            long need = ringTimeoutMs(ringTimeoutSeconds);
            if (ringMs >= need && ringMs <= AUTO_ANSWER_WINDOW_MS) {
                return IncomingAiPlan.IMMEDIATE;
            }
            if (ringMs < need) return IncomingAiPlan.AFTER_RING_TIMEOUT;
            return IncomingAiPlan.NEVER;
        }
        return IncomingAiPlan.NEVER;
    }

    public static boolean shouldAnswerNow(IncomingAiPlan plan, long ringMs, int ringTimeoutSeconds) {
        if (plan == IncomingAiPlan.IMMEDIATE) return true;
        if (plan == IncomingAiPlan.AFTER_RING_TIMEOUT) {
            return ringMs >= ringTimeoutMs(ringTimeoutSeconds);
        }
        return false;
    }

    public static String previousAppOpMode(String output) {
        if (output == null) return null;
        String[] lines = output.split("\n");
        String distinct = null;
        for (String line : lines) {
            Matcher m = APP_OP_MODE.matcher(line);
            if (m.matches()) {
                String mode = m.group(1);
                if (distinct != null && !distinct.equals(mode)) return null;
                distinct = mode;
            }
        }
        boolean noOverride = false;
        if (lines.length == 1 && "No operations.".equals(lines[0].trim())) noOverride = true;
        if (lines.length == 2 && "No operations.".equals(lines[0].trim())
                && "Default mode: default".equals(lines[1].trim())) {
            noOverride = true;
        }
        if (distinct != null) return distinct;
        return noOverride ? "default" : null;
    }

    public static String defaultGreeting() {
        return "您好，我是 AgentHand AI 电话助手。请问有什么需要我转告？";
    }

    public static String defaultOutgoingGreeting() {
        return "您好，我是 AgentHand AI 电话助手，受机主委托给您打电话。";
    }

    public static String defaultNormalReply() {
        return "礼貌询问对方称呼与来意，说明机主暂时不便接听，记下重点后转告机主回电。";
    }

    public static String defaultDeliveryReply() {
        return "请骑手把外卖放在门口或外卖柜，拍照留存即可，并说一声谢谢。";
    }

    public static String defaultCourierReply() {
        return "请将快递放到驿站或快递柜；若是生鲜或贵重件，请记下对方电话转告机主。";
    }

    public static String defaultSpamReply() {
        return "礼貌表示不需要，不透露机主任何个人信息，直接婉拒并说再见结束通话。";
    }

    /** 结构化来电分场景回复规则（纯 Java 不可变值对象，供提示词组装与单测使用）。 */
    public static final class ReplyRules {
        public final String normalReply;
        public final boolean deliveryEnabled;
        public final String deliveryReply;
        public final boolean courierEnabled;
        public final String courierReply;
        public final boolean spamEnabled;
        public final String spamReply;

        public ReplyRules(String normalReply, boolean deliveryEnabled, String deliveryReply,
                          boolean courierEnabled, String courierReply,
                          boolean spamEnabled, String spamReply) {
            this.normalReply = safeRuleText(normalReply);
            this.deliveryEnabled = deliveryEnabled;
            this.deliveryReply = safeRuleText(deliveryReply);
            this.courierEnabled = courierEnabled;
            this.courierReply = safeRuleText(courierReply);
            this.spamEnabled = spamEnabled;
            this.spamReply = safeRuleText(spamReply);
        }

        private static String safeRuleText(String s) {
            if (s == null) return "";
            String t = s.trim();
            return t.length() > 300 ? t.substring(0, 300) : t;
        }
    }

    /** 专项来电接听任务规则（针对指定号码或任意来电的定向代接策略）。 */
    public static final class IncomingTaskRule {
        public static final String TRIGGER_IMMEDIATE = "IMMEDIATE";
        public static final String TRIGGER_TIMEOUT = "TIMEOUT";

        public final String id;
        public final String title;
        public final String number;
        public final String contactName;
        public final String triggerMode;
        public final String instruction;
        public final String opening;
        public final boolean enabled;
        public final boolean oneShot;
        public final String status;
        public final long createdAtMs;

        public IncomingTaskRule(String id, String title, String number, String contactName,
                                String triggerMode, String instruction, String opening,
                                boolean enabled, boolean oneShot, String status, long createdAtMs) {
            this.id = id == null ? "" : id;
            this.title = title == null ? "" : title.trim();
            this.number = number == null ? "" : number.trim();
            this.contactName = contactName == null ? "" : contactName.trim();
            this.triggerMode = TRIGGER_IMMEDIATE.equals(triggerMode) ? TRIGGER_IMMEDIATE : TRIGGER_TIMEOUT;
            this.instruction = instruction == null ? "" : instruction.trim();
            this.opening = opening == null ? "" : opening.trim();
            this.enabled = enabled;
            this.oneShot = oneShot;
            this.status = (status == null || status.isEmpty()) ? (enabled ? "active" : "paused") : status;
            this.createdAtMs = createdAtMs;
        }

        public boolean isActive() {
            return enabled && !"completed".equals(status) && !"cancelled".equals(status);
        }
    }

    /** 匹配当前来电的专项接听任务：优先精确匹配号码，其次回退到未限定号码且未限定联系人名的通用专项任务。 */
    public static IncomingTaskRule matchIncomingTask(List<IncomingTaskRule> tasks, String incomingNumber) {
        if (tasks == null || tasks.isEmpty()) return null;
        String key = incomingNumber != null ? incomingMatchKey(incomingNumber) : null;
        IncomingTaskRule wildcard = null;
        for (IncomingTaskRule task : tasks) {
            if (task == null || !task.isActive()) continue;
            if (task.number.isEmpty()) {
                // 仅明确未指定联系人与号码的通用规则才允许匹配任意来电，防止旧脏数据或未解析姓名误伤陌生来电
                if (task.contactName.isEmpty() && wildcard == null) wildcard = task;
                continue;
            }
            if (key != null && key.equals(incomingMatchKey(task.number))) {
                return task;
            }
        }
        return wildcard;
    }

    public static String systemPrompt(String custom, boolean outgoing, String goal) {
        return systemPrompt(custom, outgoing, goal, null, null);
    }

    public static String systemPrompt(String custom, boolean outgoing, String goal,
                                      ReplyRules rules, String taskInstruction) {
        StringBuilder sb = new StringBuilder();
        sb.append("这是实时电话。开场白已由应用单独播放，严禁重复开场白、问候语或自我介绍；对方未说话或沉默时请安静等待，绝对不要主动重复开场白或连续追问。");
        sb.append("不要冒充机主或真人。使用简短自然的中文。");
        if (outgoing && goal != null && !goal.isEmpty()) {
            sb.append("\n本次拨打目标：").append(goal.trim());
        } else if (!outgoing) {
            sb.append("仅代接电话并记下可转告的简短留言。");
            if (taskInstruction != null && !taskInstruction.trim().isEmpty()) {
                String inst = taskInstruction.trim();
                if (inst.length() > MAX_PROMPT_CHARS) inst = inst.substring(0, MAX_PROMPT_CHARS);
                sb.append("\n本次专项来电接听要求（优先执行）：\n").append(inst);
            }
            if (rules != null) {
                StringBuilder ruleBlock = new StringBuilder();
                if (!rules.normalReply.isEmpty()) {
                    ruleBlock.append("\n- 普通来电：").append(rules.normalReply);
                }
                if (rules.deliveryEnabled && !rules.deliveryReply.isEmpty()) {
                    ruleBlock.append("\n- 外卖来电（对方提到外卖、骑手、送餐等）：").append(rules.deliveryReply);
                }
                if (rules.courierEnabled && !rules.courierReply.isEmpty()) {
                    ruleBlock.append("\n- 快递来电（对方提到快递、包裹、驿站、快递柜等）：").append(rules.courierReply);
                }
                if (rules.spamEnabled && !rules.spamReply.isEmpty()) {
                    ruleBlock.append("\n- 营销/推销/推广电话（贷款、办卡、房产、保险、理财等）：").append(rules.spamReply);
                }
                if (ruleBlock.length() > 0) {
                    sb.append("\n来电分类应对规则（请根据对方开场内容判断类型并执行）：").append(ruleBlock);
                }
            }
        }
        if (custom != null && !custom.trim().isEmpty()) {
            String c = custom.trim();
            if (c.length() > MAX_PROMPT_CHARS) c = c.substring(0, MAX_PROMPT_CHARS);
            sb.append("\n机主说明：\n").append(c);
        }
        sb.append("\n收尾：事项说清后可自然简短结束；对方明确要求挂断时答‘好的，再见’。");
        return sb.toString();
    }

    /** 提取号码后 4 位尾号（仅保留数字），用于候选展示避免泄露完整号码。 */
    public static String phoneTail(String number) {
        if (number == null || number.isEmpty()) return "";
        String digits = number.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return "";
        return digits.length() <= 4 ? digits : digits.substring(digits.length() - 4);
    }

    /** 通讯录候选条目（纯 JVM 可测）。 */
    public static final class ContactCandidate {
        public final String name;
        public final String number;
        public final String tail;

        public ContactCandidate(String name, String number) {
            this.name = name == null ? "" : name.trim();
            this.number = number == null ? "" : number.trim();
            this.tail = phoneTail(this.number);
        }
    }

    /** 联系人姓名匹配结果：唯一命中 / 多候选歧义 / 未找到。 */
    public static final class ContactMatchResult {
        public enum Status { UNIQUE, AMBIGUOUS, NOT_FOUND }

        public final Status status;
        public final ContactCandidate unique;
        public final List<ContactCandidate> candidates;

        public ContactMatchResult(Status status, ContactCandidate unique, List<ContactCandidate> candidates) {
            this.status = status;
            this.unique = unique;
            this.candidates = candidates;
        }
    }

    /** 文本转无声调 ASCII 拼音的轻量函数接口（Android 侧由系统 ICU 实现）。 */
    public interface PinyinEncoder {
        String encode(String text);
    }

    /**
     * 按分级策略匹配联系人姓名（容错语音谐音字），确保安全不乱拨：
     * 1) 精确名称；2) 精确拼音（同音字）；3) 模糊音拼音（平翘舌/前后鼻音）；
     * 4) 名称子串（>=2 字符）；5) 模糊拼音子串（>=4 字符）。
     * 任一级别命中唯一归一化号码即直接返回；命中 >=2 个不同号码则立即返回歧义候选。
     */
    public static ContactMatchResult matchContactByName(String rawQuery,
                                                          List<ContactCandidate> contacts,
                                                          PinyinEncoder encoder) {
        String qCompact = compactContactText(rawQuery);
        if (qCompact.isEmpty() || contacts == null || contacts.isEmpty()) {
            return new ContactMatchResult(ContactMatchResult.Status.NOT_FOUND, null,
                    java.util.Collections.emptyList());
        }

        // 先按归一化号码去重，避免同一人存了两条相同号码被误判为歧义
        List<ContactCandidate> dedup = new java.util.ArrayList<>();
        java.util.HashSet<String> seenKeys = new java.util.HashSet<>();
        for (ContactCandidate c : contacts) {
            if (c == null || c.name.isEmpty()) continue;
            String outNum = outgoingNumber(c.number);
            if (outNum == null) continue;
            String key = incomingMatchKey(outNum);
            if (key == null) key = outNum;
            if (seenKeys.add(key)) {
                dedup.add(new ContactCandidate(c.name, outNum));
            }
        }
        if (dedup.isEmpty()) {
            return new ContactMatchResult(ContactMatchResult.Status.NOT_FOUND, null,
                    java.util.Collections.emptyList());
        }

        // 1) 精确名称（忽略大小写与空白）
        List<ContactCandidate> tier = new java.util.ArrayList<>();
        for (ContactCandidate c : dedup) {
            if (compactContactText(c.name).equals(qCompact)) tier.add(c);
        }
        if (!tier.isEmpty()) return finalizeContactMatch(tier);

        String qPinyin = encodePinyinKey(encoder, rawQuery);
        String qFuzzy = fuzzyPinyinKey(qPinyin);

        // 2) 精确无声调拼音（同音字，如 李思 <-> 李四）
        if (!qPinyin.isEmpty()) {
            for (ContactCandidate c : dedup) {
                if (encodePinyinKey(encoder, c.name).equals(qPinyin)) tier.add(c);
            }
            if (!tier.isEmpty()) return finalizeContactMatch(tier);
        }

        // 3) 模糊音拼音（平翘舌/前后鼻音，如 张珊 <-> 张三）
        if (!qFuzzy.isEmpty()) {
            for (ContactCandidate c : dedup) {
                if (fuzzyPinyinKey(encodePinyinKey(encoder, c.name)).equals(qFuzzy)) tier.add(c);
            }
            if (!tier.isEmpty()) return finalizeContactMatch(tier);
        }

        // 4) 名称子串包含（查询词 >= 2 字符）
        if (qCompact.length() >= 2) {
            for (ContactCandidate c : dedup) {
                if (compactContactText(c.name).contains(qCompact)) tier.add(c);
            }
            if (!tier.isEmpty()) return finalizeContactMatch(tier);
        }

        // 5) 模糊音拼音子串包含（查询词拼音 >= 4 字符）
        if (qFuzzy.length() >= 4) {
            for (ContactCandidate c : dedup) {
                String cFuzzy = fuzzyPinyinKey(encodePinyinKey(encoder, c.name));
                if (!cFuzzy.isEmpty() && cFuzzy.contains(qFuzzy)) tier.add(c);
            }
            if (!tier.isEmpty()) return finalizeContactMatch(tier);
        }

        return new ContactMatchResult(ContactMatchResult.Status.NOT_FOUND, null,
                java.util.Collections.emptyList());
    }

    private static ContactMatchResult finalizeContactMatch(List<ContactCandidate> hits) {
        if (hits.size() == 1) {
            return new ContactMatchResult(ContactMatchResult.Status.UNIQUE, hits.get(0), hits);
        }
        int cap = Math.min(8, hits.size());
        return new ContactMatchResult(ContactMatchResult.Status.AMBIGUOUS, null,
                new java.util.ArrayList<>(hits.subList(0, cap)));
    }

    private static String compactContactText(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder();
        String lower = s.trim().toLowerCase(java.util.Locale.ROOT);
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if (Character.isWhitespace(ch) || ch == '-' || ch == '_' || ch == '·' || ch == '.') continue;
            sb.append(ch);
        }
        return sb.toString();
    }

    private static String encodePinyinKey(PinyinEncoder encoder, String raw) {
        if (encoder == null || raw == null || raw.trim().isEmpty()) return "";
        String encoded = encoder.encode(raw);
        if (encoded == null) return "";
        String lower = encoded.toLowerCase(java.util.Locale.ROOT);
        StringBuilder sb = new StringBuilder(lower.length());
        for (int i = 0; i < lower.length(); i++) {
            char ch = lower.charAt(i);
            if ((ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9')) sb.append(ch);
        }
        return sb.toString();
    }

    /** 中文语音识别常见模糊音折叠：平翘舌与前后鼻音。 */
    public static String fuzzyPinyinKey(String pinyin) {
        if (pinyin == null || pinyin.isEmpty()) return "";
        String s = pinyin.toLowerCase(java.util.Locale.ROOT);
        s = s.replace("zh", "z").replace("ch", "c").replace("sh", "s");
        s = s.replace("ing", "in").replace("eng", "en").replace("ang", "an");
        return s;
    }

    /**
     * 决定 call_summaries 是否应进入长轮询等待：
     * 只要本次请求携带了 ack_ids（确认已读），默认立即返回不再阻塞等待 wait_ms，
     * 仅当未传 ack_ids（或显式传 wait_after_ack=true）且 unreadOnly && waitMs > 0 时才等待。
     */
    public static boolean shouldWaitForSummaries(boolean unreadOnly, long waitMs,
                                                 int ackRequestCount, boolean waitAfterAck) {
        if (!unreadOnly || waitMs <= 0L) return false;
        return ackRequestCount <= 0 || waitAfterAck;
    }

    /** 判断候选助手文本是否与已落盘的首轮开场白重复（含接管中断产生的截断前缀）。 */
    public static boolean isDuplicateGreetingLine(boolean userHasSpoken, String sentGreeting,
                                                  String lastRole, String lastText, String candidate) {
        if (userHasSpoken || !"assistant".equals(lastRole)) return false;
        String g = sentGreeting == null ? "" : sentGreeting.trim();
        String c = candidate == null ? "" : candidate.trim();
        String last = lastText == null ? "" : lastText.trim();
        if (g.isEmpty() || c.isEmpty() || !g.equals(last)) return false;
        return g.equals(c) || g.startsWith(c);
    }

    /** 仅记录 AI 实际参与过（外呼、AI 代接、已启动 AI 会话或已有逐字稿）的通话，排除机主手动接听/拒接/未接普通来电。 */
    public static boolean shouldRecordCallHistory(boolean outgoing, boolean answeredByAi,
                                                  boolean aiStarted, boolean hasTranscript) {
        return outgoing || answeredByAi || aiStarted || hasTranscript;
    }

    /**
     * 生成 call_status 始终存在的 detail 字段：
     * 所有前置条件就绪且无运行错误时返回空串 ""；缺失任一项时清晰写明缺什么。
     */
    public static String buildStatusDetail(boolean enabled, boolean phonePerms,
                                           boolean shellConnected, boolean companionSupported,
                                           boolean companionReady, boolean audioVerified,
                                           boolean credentialsConfigured, String lastError,
                                           String probeReason) {
        java.util.List<String> missing = new java.util.ArrayList<>();
        if (!enabled) missing.add("ai_call_disabled");
        if (!phonePerms) missing.add("phone_permissions");
        if (!shellConnected) missing.add("shizuku_not_connected");
        if (!companionSupported) missing.add("companion_unsupported");
        else if (!companionReady) missing.add("companion_permission");
        if (!audioVerified) missing.add("call_audio_unverified");
        if (!credentialsConfigured) missing.add("volc_credentials");
        String err = lastError == null ? "" : lastError.trim();
        String probe = probeReason == null ? "" : probeReason.trim();
        if (missing.isEmpty() && err.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        if (!missing.isEmpty()) {
            sb.append("missing: ").append(String.join(", ", missing));
        }
        if (!err.isEmpty() && !sb.toString().contains(err)) {
            if (sb.length() > 0) sb.append("; ");
            sb.append(err);
        }
        if (!audioVerified && !probe.isEmpty() && !sb.toString().contains(probe)) {
            if (sb.length() > 0) sb.append("; audio_probe: ");
            sb.append(probe);
        }
        return sb.toString();
    }

    /** 构造受严格白名单约束的电话伴侣权限命令参数数组，彻底替代 sh -c 执行。 */
    public static String[] buildCallTelecomCommand(int op, int userId, String packageName, String arg) {
        if (userId < 0 || packageName == null || !SAFE_PACKAGE_NAME.matcher(packageName).matches()) {
            return null;
        }
        String user = String.valueOf(userId);
        switch (op) {
            case TELECOM_OP_GET_APPOP:
                return new String[]{"cmd", "appops", "get", "--user", user, packageName, "MANAGE_ONGOING_CALLS"};
            case TELECOM_OP_SET_APPOP:
                if (arg == null || !SAFE_APP_OP_SET_MODE.matcher(arg).matches()) return null;
                return new String[]{"cmd", "appops", "set", "--user", user, packageName, "MANAGE_ONGOING_CALLS", arg};
            case TELECOM_OP_SET_COMPANION:
                if (!"0".equals(arg) && !"1".equals(arg)) return null;
                return new String[]{"cmd", "telecom", "add-or-remove-call-companion-app", packageName, arg};
            default:
                return null;
        }
    }

    /**
     * 评估进行中的 AI 通话是否触发无声/长时静默/最长时长自动挂断兜底。
     * 返回应记录的 end_reason；无需挂断时返回 null。
     */
    public static String evaluateWatchdog(long nowMs, long aiStartedMs, long greetingDoneMs,
                                          long lastActivityMs, boolean userHasSpoken,
                                          boolean greetingConfigured) {
        if (aiStartedMs <= 0L || nowMs <= aiStartedMs) return null;
        if (nowMs - aiStartedMs >= CALL_MAX_DURATION_MS) return "max_duration_timeout";
        if (!userHasSpoken) {
            if (greetingConfigured && greetingDoneMs > 0L
                    && nowMs - greetingDoneMs >= CALL_NO_SPEECH_AFTER_GREETING_MS) {
                return "no_speech_timeout";
            }
            if (nowMs - aiStartedMs >= CALL_NO_SPEECH_FALLBACK_MS) {
                return "no_speech_timeout";
            }
            return null;
        }
        if (lastActivityMs > 0L && nowMs - lastActivityMs >= CALL_IDLE_TIMEOUT_MS) {
            return "idle_timeout";
        }
        return null;
    }

    /** 通话结束后的轻量确定性结构化摘要，零额外 LLM 延迟。 */
    public static final class CallDigest {
        public final String brief;
        public final String outcome;
        public final List<String> pickupCodes;
        public final List<String> times;
        public final List<String> phoneNumbers;

        public CallDigest(String brief, String outcome,
                          List<String> pickupCodes, List<String> times, List<String> phoneNumbers) {
            this.brief = brief;
            this.outcome = outcome;
            this.pickupCodes = pickupCodes;
            this.times = times;
            this.phoneNumbers = phoneNumbers;
        }
    }

    /** 从逐字稿与通话元数据提取单行摘要及关键槽位（取件码/时间/手机号）。 */
    public static CallDigest buildCallDigest(String direction, int durationSec, String goal,
                                             String endReason, boolean takeover,
                                             List<String> callerLines, List<String> aiLines) {
        String er = endReason == null ? "" : endReason.trim();
        String outcome;
        if (takeover || "user_takeover".equals(er)) {
            outcome = "user_takeover";
        } else if ("no_speech_timeout".equals(er) || "idle_timeout".equals(er)
                || "max_duration_timeout".equals(er)) {
            outcome = er;
        } else if (er.endsWith("_error") || er.endsWith("failed") || er.endsWith("IOException")
                || er.endsWith("missing") || er.contains("error")) {
            outcome = "error";
        } else {
            outcome = "completed";
        }

        java.util.List<String> allLines = new java.util.ArrayList<>();
        if (callerLines != null) allLines.addAll(callerLines);
        if (aiLines != null) allLines.addAll(aiLines);
        List<String> codes = extractMatches(DIGEST_CODE_PATTERN, allLines, 1, 3);
        List<String> times = extractMatches(DIGEST_TIME_PATTERN, allLines, 0, 3);
        List<String> phones = extractMatches(DIGEST_PHONE_PATTERN, allLines, 1, 3);

        StringBuilder sb = new StringBuilder();
        sb.append("outgoing".equals(direction) ? "外呼" : "来电")
                .append(' ').append(Math.max(0, durationSec)).append('s');
        if ("user_takeover".equals(outcome)) sb.append(" · 人工接管");
        else if ("no_speech_timeout".equals(outcome)) sb.append(" · 对方无声自动挂断");
        else if ("idle_timeout".equals(outcome)) sb.append(" · 长时静默自动挂断");
        else if ("max_duration_timeout".equals(outcome)) sb.append(" · 达最长时长自动挂断");

        String g = goal == null ? "" : goal.trim().replace('\n', ' ');
        if (!g.isEmpty()) {
            sb.append(" · ").append(truncate(g, 24));
        }

        if (callerLines != null && !callerLines.isEmpty()) {
            StringBuilder callerBuf = new StringBuilder();
            for (String line : callerLines) {
                if (line == null) continue;
                String t = line.trim().replace('\n', ' ');
                if (t.isEmpty()) continue;
                if (callerBuf.length() > 0) callerBuf.append(" / ");
                callerBuf.append(t);
                if (callerBuf.length() >= 48) break;
            }
            if (callerBuf.length() > 0) {
                sb.append(" · 对方：").append(truncate(callerBuf.toString(), 48));
            }
        }

        if (!codes.isEmpty()) sb.append(" · 码:").append(String.join(",", codes));
        if (!times.isEmpty()) sb.append(" · 时间:").append(String.join(",", times));
        if (!phones.isEmpty()) sb.append(" · 号码:").append(String.join(",", phones));

        String brief = truncate(sb.toString(), 140);
        return new CallDigest(brief, outcome, codes, times, phones);
    }

    private static List<String> extractMatches(Pattern p, List<String> lines, int group, int max) {
        java.util.LinkedHashSet<String> found = new java.util.LinkedHashSet<>();
        for (String line : lines) {
            if (line == null || line.isEmpty()) continue;
            Matcher m = p.matcher(line);
            while (m.find() && found.size() < max) {
                String v = m.group(group);
                if (v == null) continue;
                v = v.trim();
                if (!v.isEmpty()) found.add(v);
            }
            if (found.size() >= max) break;
        }
        return new java.util.ArrayList<>(found);
    }

    private static String truncate(String s, int maxChars) {
        if (s == null || s.length() <= maxChars) return s == null ? "" : s;
        return s.substring(0, Math.max(1, maxChars - 1)) + "…";
    }
}