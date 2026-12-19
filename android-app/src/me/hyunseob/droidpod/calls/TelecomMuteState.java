package me.hyunseob.droidpod.calls;

/** Android 14+ sends legacy audio state on bind, then a dedicated mute callback. */
public final class TelecomMuteState {
    public enum Source { LEGACY_AUDIO, MUTE_CALLBACK }
    public enum Update { CHANGED, DUPLICATE, IGNORED_LEGACY }

    private final boolean dedicatedMuteCallback;
    private Boolean value;

    public TelecomMuteState(boolean dedicatedMuteCallback) {
        this.dedicatedMuteCallback = dedicatedMuteCallback;
    }

    public Boolean value() {
        return value;
    }

    public Update update(Source source, boolean muted) {
        if (dedicatedMuteCallback && source == Source.LEGACY_AUDIO && value != null) {
            return Update.IGNORED_LEGACY;
        }
        if (value != null && value == muted) return Update.DUPLICATE;
        value = muted;
        return Update.CHANGED;
    }

    public void reset() {
        value = null;
    }
}