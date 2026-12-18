package me.hyunseob.droidpod;

import java.util.ArrayList;
import java.util.List;

/**
 * What phone_status lists under issues: each permission or setup check that
 * needs the user, with what they have to do about it. Nothing here touches
 * Android; the service asks Android for the four flags.
 */
final class StatusIssues {
    private StatusIssues() {
    }

    static final class Issue {
        final String code;
        final String userAction;

        private Issue(String code, String userAction) {
            this.code = code;
            this.userAction = userAction;
        }
    }

    /** @param nowSeconds the wall clock, in seconds since the epoch */
    static List<Issue> collect(
            BridgeState st,
            boolean accessibilityEnabled,
            boolean notifListenerEnabled,
            boolean batteryOptIgnored,
            boolean postNotifsGranted,
            long nowSeconds) {
        return collect(st, accessibilityEnabled, false, notifListenerEnabled,
                batteryOptIgnored, postNotifsGranted, nowSeconds);
    }

    /** 区分无障碍开关未开（accessibility_disabled）与开关开着但服务未绑定（accessibility_not_bound）。 */
    static List<Issue> collect(
            BridgeState st,
            boolean accessibilityEnabled,
            boolean accessibilitySettingEnabled,
            boolean notifListenerEnabled,
            boolean batteryOptIgnored,
            boolean postNotifsGranted,
            long nowSeconds) {
        return collect(st, accessibilityEnabled, accessibilitySettingEnabled, notifListenerEnabled,
                batteryOptIgnored, postNotifsGranted, false, nowSeconds);
    }

    /** 完整收集状态告警，包含无障碍掉绑定与虚拟屏助手（Shizuku）离线提示。 */
    static List<Issue> collect(
            BridgeState st,
            boolean accessibilityEnabled,
            boolean accessibilitySettingEnabled,
            boolean notifListenerEnabled,
            boolean batteryOptIgnored,
            boolean postNotifsGranted,
            boolean virtualDisplayUnavailable,
            long nowSeconds) {
        List<Issue> issues = new ArrayList<>();
        if (!accessibilityEnabled) {
            if (accessibilitySettingEnabled) {
                issues.add(new Issue("accessibility_not_bound",
                        "AgentHand accessibility toggle is ON, but Android did not bind the service. Toggle AgentHand OFF and back ON under Settings > Accessibility."));
            } else {
                issues.add(new Issue("accessibility_disabled",
                        "Enable AgentHand under Settings > Accessibility (on Android 13+, first open App info > menu > Allow restricted settings)."));
            }
        }
        if (!notifListenerEnabled) {
            issues.add(new Issue("notification_listener_disabled",
                    "Enable Notification access for AgentHand under Settings > Notifications > Notification access."));
        }
        if (!batteryOptIgnored) {
            issues.add(new Issue("battery_optimization_active",
                    "Set AgentHand battery usage to Unrestricted under Settings > Apps > AgentHand > Battery so Android does not stop it in the background."));
        }
        if (st.tsKeyExpired) {
            issues.add(new Issue("tailscale_key_expired",
                    "The Tailscale node key expired. Open AgentHand to sign in again and disable key expiry in the Tailscale admin console."));
        } else if (st.tsKeyExpiringSoon && st.tsKeyExpiryAt > 0L) {
            int days = Alerts.daysUntilKeyExpiry(st.tsKeyExpiryAt, nowSeconds);
            issues.add(new Issue("tailscale_key_expiring_soon",
                    "Tailscale node key expires in " + days + " day(s). Disable key expiry for this device in the Tailscale admin console."));
        }
        if (!st.recentBackgroundKillNotice.isEmpty()) {
            issues.add(new Issue("background_kill_detected", st.recentBackgroundKillNotice));
        }
        if (!postNotifsGranted) {
            issues.add(new Issue("post_notifications_denied",
                    "Allow notifications for AgentHand under Settings > Apps > AgentHand > Notifications so the foreground service status stays visible."));
        }
        if (virtualDisplayUnavailable) {
            issues.add(new Issue("virtual_display_unavailable",
                    "Background virtual display is enabled, but Shizuku or the shell helper is stopped. Open Shizuku to restart it, or switch execution mode to main_screen."));
        }
        if (!st.setupError.isEmpty()) {
            issues.add(new Issue("tailscale_setup_incomplete",
                    "Finish Tailscale setup in the AgentHand app: " + st.setupError));
        }
        return issues;
    }
}
