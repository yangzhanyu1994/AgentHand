package me.hyunseob.droidpod.calls;

/** Main-thread policy only. Runtime binds the lease to a single Call and its InCallService. */
public final class TelecomMuteLease {
    public enum Release {
        PRESERVE,
        VERIFY_OVERRIDE,
        REQUEST_UNMUTE,
        VERIFY_UNMUTED;

        public boolean confirmed(boolean sameCall, Boolean telecomMuted, Boolean hardwareMuted) {
            switch (this) {
                case PRESERVE:
                case VERIFY_OVERRIDE:
                    return !sameCall || telecomMuted != null && telecomMuted == hardwareMuted;
                case REQUEST_UNMUTE:
                case VERIFY_UNMUTED:
                    return hardwareMuted != null && !hardwareMuted
                            && (!sameCall || telecomMuted != null && !telecomMuted);
                default:
                    return false;
            }
        }
    }

    private final boolean originalMuted;
    private boolean muteRequested;
    private boolean telecomAcknowledged;
    private boolean relinquished;
    private boolean releasing;

    private TelecomMuteLease(boolean originalMuted) {
        this.originalMuted = originalMuted;
        this.telecomAcknowledged = originalMuted;
    }

    public boolean needsMuteRequest() {
        return !originalMuted;
    }

    public void markMuteRequested() {
        if (!needsMuteRequest() || muteRequested || releasing) {
            throw new IllegalStateException("mute lease");
        }
        muteRequested = true;
    }

    /** False after an acknowledged mute means Telecom or the user took back control. */
    public boolean observeTelecomMute(boolean muted) {
        if (releasing || relinquished) return false;
        if (muted) {
            telecomAcknowledged = true;
        } else if (telecomAcknowledged) {
            relinquished = true;
            return true;
        }
        return false;
    }

    public boolean isConfirmed(Boolean telecomMuted, Boolean hardwareMuted) {
        return !releasing && !relinquished && telecomAcknowledged
                && telecomMuted != null && telecomMuted
                && hardwareMuted != null && hardwareMuted;
    }

    public boolean relinquished() {
        return relinquished;
    }

    public Release beginRelease(boolean sameCall) {
        boolean alreadyReleasing = releasing;
        releasing = true;
        if (relinquished) return Release.VERIFY_OVERRIDE;
        if (!muteRequested) return Release.PRESERVE;
        if (sameCall && !alreadyReleasing) return Release.REQUEST_UNMUTE;
        return Release.VERIFY_UNMUTED;
    }

    public static TelecomMuteLease fromBaseline(Boolean telecomMuted, Boolean hardwareMuted) {
        if (telecomMuted == null || !telecomMuted.equals(hardwareMuted)) return null;
        return new TelecomMuteLease(telecomMuted);
    }
}