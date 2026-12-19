package me.hyunseob.droidpod.calls;

/** Who may be handed to AI on an incoming cellular call. */
public enum AnswerMode {
    ALL,
    SELECTED_CONTACTS,
    TIMEOUT,
    OFF;

    public static AnswerMode fromWire(String raw) {
        if (raw == null || raw.isEmpty()) return OFF;
        try {
            return valueOf(raw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            return OFF;
        }
    }

    public String wire() {
        return name();
    }
}