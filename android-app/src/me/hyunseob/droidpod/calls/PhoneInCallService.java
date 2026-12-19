package me.hyunseob.droidpod.calls;

import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.telecom.Call;
import android.telecom.CallAudioState;
import android.telecom.InCallService;

/** Non-UI companion InCallService; the system dialer keeps call UI and ringtone. */
public final class PhoneInCallService extends InCallService {
    private final Call.Callback callback = new Call.Callback() {
        @Override
        public void onStateChanged(Call call, int state) {
            CallManager.get(getApplicationContext()).onCallChanged(PhoneInCallService.this, call);
        }

        @Override
        public void onDetailsChanged(Call call, Call.Details details) {
            CallManager.get(getApplicationContext()).onCallChanged(PhoneInCallService.this, call);
        }
    };
    private final java.util.HashSet<Call> attached = new java.util.HashSet<>();
    private final TelecomMuteState muteState =
            new TelecomMuteState(Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE);

    public Boolean telecomMuted() {
        return muteState.value();
    }

    boolean tracks(Call call) {
        if (!attached.contains(call)) return false;
        Call only = null;
        for (Call c : getCalls()) {
            if (c.getState() != Call.STATE_DISCONNECTED) {
                if (only != null) return false;
                only = c;
            }
        }
        return only == call;
    }

    boolean canReleaseMute(Call call) {
        return CallManager.canReleaseTelecomMute(
                attached.contains(call) && hasCall(call),
                call.getState(),
                otherStates(call));
    }

    private boolean hasCall(Call call) {
        for (Call c : getCalls()) {
            if (c == call) return true;
        }
        return false;
    }

    private java.util.List<Integer> otherStates(Call call) {
        java.util.ArrayList<Integer> out = new java.util.ArrayList<>();
        for (Call c : getCalls()) {
            if (c != call) out.add(c.getState());
        }
        return out;
    }

    public boolean requestMute(Call call, boolean muted) {
        boolean allowed = muted
                ? call.getState() == Call.STATE_ACTIVE && tracks(call)
                : canReleaseMute(call);
        if (!allowed) return false;
        try {
            setMuted(muted);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onCallAudioStateChanged(CallAudioState audioState) {
        reportMute(TelecomMuteState.Source.LEGACY_AUDIO, audioState.isMuted());
    }

    @Override
    public void onMuteStateChanged(boolean isMuted) {
        reportMute(TelecomMuteState.Source.MUTE_CALLBACK, isMuted);
    }

    private void reportMute(TelecomMuteState.Source source, boolean muted) {
        TelecomMuteState.Update update = muteState.update(source, muted);
        if (update == TelecomMuteState.Update.CHANGED) {
            CallManager.get(getApplicationContext()).onTelecomMuteChanged(this, muted);
        }
    }

    @Override
    public IBinder onBind(Intent intent) {
        CallManager.PhoneInCallServiceHolder.set(this);
        return super.onBind(intent);
    }

    @Override
    public void onCallAdded(Call call) {
        super.onCallAdded(call);
        attached.add(call);
        call.registerCallback(callback);
        CallManager.get(getApplicationContext()).onCallAdded(this, call);
    }

    @Override
    public void onCallRemoved(Call call) {
        call.unregisterCallback(callback);
        attached.remove(call);
        CallManager.get(getApplicationContext()).onCallRemoved(this, call);
        super.onCallRemoved(call);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        CallManager.PhoneInCallServiceHolder.set(null);
        clearCalls();
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        clearCalls();
        super.onDestroy();
    }

    private void clearCalls() {
        java.util.ArrayList<Call> removing = new java.util.ArrayList<>(attached);
        attached.clear();
        muteState.reset();
        CallManager mgr = CallManager.get(getApplicationContext());
        for (Call call : removing) {
            call.unregisterCallback(callback);
            mgr.onCallRemoved(this, call);
        }
    }
}