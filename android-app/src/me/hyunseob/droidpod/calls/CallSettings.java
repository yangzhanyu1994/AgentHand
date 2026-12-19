package me.hyunseob.droidpod.calls;

import android.content.Context;
import android.content.SharedPreferences;
import java.util.HashSet;
import java.util.Set;
import me.hyunseob.droidpod.shell.ShellCallAudio;

/** User call feature preferences (SharedPreferences). */
public final class CallSettings {
    private static final String PREFS = "droidpod_call_settings";
    private static final String KEY_ENABLED = "enabled";
    private static final String KEY_ANSWER_MODE = "answer_mode";
    private static final String KEY_RING_TIMEOUT = "ring_timeout_sec";
    private static final String KEY_ALLOW_HIDDEN = "allow_hidden";
    private static final String KEY_SELECTED = "selected_numbers";
    private static final String KEY_GREETING = "greeting";
    private static final String KEY_OUT_GREETING = "outgoing_greeting";
    private static final String KEY_PERSONA = "persona";
    private static final String KEY_SPEAKER = "speaker";
    private static final String KEY_AUDIO_VERIFIED = "audio_verified";
    private static final String KEY_AUDIO_MODE = "audio_mode";
    private static final String KEY_DEFAULT_SIM_SLOT = "default_sim_slot";
    private static final String KEY_REPLY_NORMAL = "reply_normal";
    private static final String KEY_REPLY_DELIVERY_ON = "reply_delivery_on";
    private static final String KEY_REPLY_DELIVERY = "reply_delivery";
    private static final String KEY_REPLY_COURIER_ON = "reply_courier_on";
    private static final String KEY_REPLY_COURIER = "reply_courier";
    private static final String KEY_REPLY_SPAM_ON = "reply_spam_on";
    private static final String KEY_REPLY_SPAM = "reply_spam";

    private final SharedPreferences sp;

    public CallSettings(Context ctx) {
        sp = ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public boolean enabled() {
        return sp.getBoolean(KEY_ENABLED, false);
    }

    public void setEnabled(boolean v) {
        sp.edit().putBoolean(KEY_ENABLED, v).apply();
    }

    public AnswerMode answerMode() {
        return AnswerMode.fromWire(sp.getString(KEY_ANSWER_MODE, AnswerMode.OFF.wire()));
    }

    public void setAnswerMode(AnswerMode mode) {
        sp.edit().putString(KEY_ANSWER_MODE, mode.wire()).apply();
    }

    public int ringTimeoutSeconds() {
        return CallPolicy.clampRingTimeoutSeconds(sp.getInt(KEY_RING_TIMEOUT, CallPolicy.DEFAULT_RING_TIMEOUT_SECONDS));
    }

    public void setRingTimeoutSeconds(int sec) {
        sp.edit().putInt(KEY_RING_TIMEOUT, CallPolicy.clampRingTimeoutSeconds(sec)).apply();
    }

    public boolean allowHiddenNumbers() {
        return sp.getBoolean(KEY_ALLOW_HIDDEN, false);
    }

    public Set<String> selectedNumbers() {
        Set<String> raw = sp.getStringSet(KEY_SELECTED, null);
        if (raw == null) return new HashSet<>();
        return new HashSet<>(raw);
    }

    public void setSelectedNumbers(Set<String> numbers) {
        sp.edit().putStringSet(KEY_SELECTED, new HashSet<>(numbers)).apply();
    }

    public String greeting() {
        return sp.getString(KEY_GREETING, CallPolicy.defaultGreeting());
    }

    public void setGreeting(String v) {
        sp.edit().putString(KEY_GREETING, v).apply();
    }

    public String outgoingGreeting() {
        return sp.getString(KEY_OUT_GREETING, CallPolicy.defaultOutgoingGreeting());
    }

    public String persona() {
        return sp.getString(KEY_PERSONA, "");
    }

    public void setPersona(String v) {
        sp.edit().putString(KEY_PERSONA, v == null ? "" : v).apply();
    }

    public String speaker() {
        return sp.getString(KEY_SPEAKER, "zh_female_vv_jupiter_bigtts");
    }

    public boolean audioVerified() {
        return sp.getBoolean(KEY_AUDIO_VERIFIED, false);
    }

    public void setAudioVerified(boolean v) {
        sp.edit().putBoolean(KEY_AUDIO_VERIFIED, v).apply();
    }

    public int audioModeWire() {
        String m = sp.getString(KEY_AUDIO_MODE, "AUTO");
        if ("DIRECT".equals(m)) return ShellCallAudio.DIRECT;
        if ("REDIRECT".equals(m)) return ShellCallAudio.REDIRECT;
        return ShellCallAudio.AUTO;
    }

    public void setAudioModeWire(int wire) {
        String name = wire == ShellCallAudio.DIRECT ? "DIRECT"
                : wire == ShellCallAudio.REDIRECT ? "REDIRECT" : "AUTO";
        sp.edit().putString(KEY_AUDIO_MODE, name).apply();
    }

    /** 全局默认外呼 SIM 卡槽：0=跟随系统默认，1=卡1，2=卡2。 */
    public int defaultSimSlot() {
        return CallPolicy.normalizeSimSlot(sp.getInt(KEY_DEFAULT_SIM_SLOT, CallPolicy.SIM_SLOT_DEFAULT));
    }

    public void setDefaultSimSlot(int slot) {
        sp.edit().putInt(KEY_DEFAULT_SIM_SLOT, CallPolicy.normalizeSimSlot(slot)).apply();
    }

    public String normalReply() {
        return sp.getString(KEY_REPLY_NORMAL, CallPolicy.defaultNormalReply());
    }

    public void setNormalReply(String v) {
        sp.edit().putString(KEY_REPLY_NORMAL, v == null ? "" : v.trim()).apply();
    }

    public boolean deliveryEnabled() {
        return sp.getBoolean(KEY_REPLY_DELIVERY_ON, true);
    }

    public void setDeliveryEnabled(boolean v) {
        sp.edit().putBoolean(KEY_REPLY_DELIVERY_ON, v).apply();
    }

    public String deliveryReply() {
        return sp.getString(KEY_REPLY_DELIVERY, CallPolicy.defaultDeliveryReply());
    }

    public void setDeliveryReply(String v) {
        sp.edit().putString(KEY_REPLY_DELIVERY, v == null ? "" : v.trim()).apply();
    }

    public boolean courierEnabled() {
        return sp.getBoolean(KEY_REPLY_COURIER_ON, true);
    }

    public void setCourierEnabled(boolean v) {
        sp.edit().putBoolean(KEY_REPLY_COURIER_ON, v).apply();
    }

    public String courierReply() {
        return sp.getString(KEY_REPLY_COURIER, CallPolicy.defaultCourierReply());
    }

    public void setCourierReply(String v) {
        sp.edit().putString(KEY_REPLY_COURIER, v == null ? "" : v.trim()).apply();
    }

    public boolean spamEnabled() {
        return sp.getBoolean(KEY_REPLY_SPAM_ON, true);
    }

    public void setSpamEnabled(boolean v) {
        sp.edit().putBoolean(KEY_REPLY_SPAM_ON, v).apply();
    }

    public String spamReply() {
        return sp.getString(KEY_REPLY_SPAM, CallPolicy.defaultSpamReply());
    }

    public void setSpamReply(String v) {
        sp.edit().putString(KEY_REPLY_SPAM, v == null ? "" : v.trim()).apply();
    }

    public CallPolicy.ReplyRules replyRules() {
        return new CallPolicy.ReplyRules(
                normalReply(),
                deliveryEnabled(), deliveryReply(),
                courierEnabled(), courierReply(),
                spamEnabled(), spamReply());
    }
}