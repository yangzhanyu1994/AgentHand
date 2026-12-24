package me.hyunseob.droidpod.skills;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.Context;
import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import me.hyunseob.droidpod.R;
import me.hyunseob.droidpod.RpcDispatcher;
import me.hyunseob.droidpod.display.VirtualDisplayController;

/**
 * 手机端「技能记忆」独立管理界面。
 * 根视图携带 R.id.skill_memory_panel，由 PhoneAccessibilityService.isProtectedNode 从远程读屏和截图中排除。
 */
public final class SkillMemoryUi {
    private static final int BG = 0xFF101318;
    private static final int CARD = 0xFF181D24;
    private static final int STROKE = 0xFF28303C;
    private static final int TEXT = 0xFFF1F5F9;
    private static final int TEXT_DIM = 0xFF94A3B8;
    private static final int ACCENT = 0xFF3B82F6;
    private static final int DANGER = 0xFFEF4444;

    private SkillMemoryUi() {}

    /** 打开独立的技能记忆管理对话框（完整包含总开关、概览、教学入口、分组列表、授权与数据管理）。 */
    public static void showManagerDialog(Activity activity, List<String> pairedClients) {
        if (activity == null || activity.isFinishing()) return;
        ScrollView scroll = new ScrollView(activity);
        scroll.setId(R.id.skill_memory_panel);
        scroll.setBackgroundColor(BG);

        LinearLayout root = new LinearLayout(activity);
        root.setId(R.id.skill_memory_panel);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(activity, 14);
        root.setPadding(pad, pad, pad, pad);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        Runnable[] refresher = new Runnable[1];
        refresher[0] = () -> renderManagerContent(activity, root, pairedClients, refresher[0]);
        refresher[0].run();

        new AlertDialog.Builder(activity)
                .setTitle(R.string.skill_memory_title)
                .setView(scroll)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private static void renderManagerContent(Activity activity, LinearLayout root,
                                             List<String> pairedClients, Runnable refresh) {
        root.removeAllViews();
        SkillStore store = SkillStore.get(activity);
        JSONObject stats = store.getOverviewStats();
        JSONArray skills = store.listSkills();

        // 1. 教学进行中常驻状态条
        TeachingSession.Snapshot teach = TeachingSession.get().snapshot();
        if (teach.active || teach.readyForReview) {
            LinearLayout banner = card(activity);
            String title = teach.active
                    ? activity.getString(R.string.skill_teaching_banner_active,
                            teach.appPackage, (int) (teach.remainingMs / 1000L), teach.steps.size())
                    : activity.getString(R.string.skill_teaching_banner_review,
                            teach.appPackage, teach.steps.size());
            banner.addView(label(activity, title, 13, TEXT, true));
            LinearLayout row = hRow(activity);
            if (teach.active) {
                Button doneBtn = smallBtn(activity, activity.getString(R.string.skill_teaching_finish), ACCENT);
                doneBtn.setOnClickListener(v -> {
                    TeachingSession.get().finishRecordingForReview();
                    refresh.run();
                });
                row.addView(doneBtn);
                if (SkillPolicy.INTENT_NAV_CAPTURE.equals(teach.intent)) {
                    Button capBtn = smallBtn(activity, activity.getString(R.string.skill_teaching_mark_capture), ACCENT);
                    capBtn.setOnClickListener(v -> {
                        TeachingSession.get().appendCaptureEndpoint("capture_anchor", "header");
                        refresh.run();
                    });
                    row.addView(capBtn);
                }
            } else {
                Button saveBtn = smallBtn(activity, activity.getString(R.string.skill_teaching_save_candidate), ACCENT);
                saveBtn.setOnClickListener(v -> {
                    JSONObject saved = TeachingSession.get().saveReviewed(activity, true);
                    if (saved.optBoolean("ok", false)) {
                        Toast.makeText(activity, R.string.skill_teaching_saved_toast, Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(activity, activity.getString(R.string.skill_action_failed,
                                saved.optString("error_code", "error")), Toast.LENGTH_SHORT).show();
                    }
                    refresh.run();
                });
                row.addView(saveBtn);
            }
            Button cancelBtn = smallBtn(activity, activity.getString(R.string.action_cancel), DANGER);
            cancelBtn.setOnClickListener(v -> {
                TeachingSession.get().cancel("owner_cancelled");
                refresh.run();
            });
            row.addView(cancelBtn);
            banner.addView(row, topMargin(activity, 8));
            root.addView(banner, topMargin(activity, 6));
        }

        // 2. 总开关卡片（分离自动学习 / 自动复用 / 跨客户端借用）
        LinearLayout swCard = card(activity);
        swCard.addView(label(activity, activity.getString(R.string.skill_switches_title), 14, TEXT, true));
        swCard.addView(label(activity, activity.getString(R.string.skill_switches_desc), 12, TEXT_DIM, false), topMargin(activity, 4));
        swCard.addView(switchRow(activity, activity.getString(R.string.skill_auto_learn_label),
                stats.optBoolean("auto_learn", false), checked -> {
                    store.setAutoLearnEnabled(checked);
                    refresh.run();
                }), topMargin(activity, 8));
        swCard.addView(switchRow(activity, activity.getString(R.string.skill_auto_replay_label),
                stats.optBoolean("auto_replay", false), checked -> {
                    store.setAutoReplayEnabled(checked);
                    refresh.run();
                }), topMargin(activity, 6));
        swCard.addView(switchRow(activity, activity.getString(R.string.skill_cross_client_share_label),
                stats.optBoolean("cross_client_share", false), checked -> {
                    store.setCrossClientShareEnabled(checked);
                    refresh.run();
                }), topMargin(activity, 6));
        root.addView(swCard, topMargin(activity, 8));

        // 3. 概览指标卡片（仅展示真实数据，无对照数据时不显示节省）
        LinearLayout ovCard = card(activity);
        ovCard.addView(label(activity, activity.getString(R.string.skill_overview_title), 14, TEXT, true));
        long recentMs = stats.optLong("recent_duration_ms", 0L);
        String recentStr = recentMs > 0 ? (recentMs + " ms") : "-";
        String overviewLine = activity.getString(R.string.skill_overview_line,
                stats.optInt("enabled_count", 0),
                stats.optInt("today_success_count", 0),
                stats.optInt("today_fallback_count", 0),
                recentStr);
        ovCard.addView(label(activity, overviewLine, 12, TEXT_DIM, false), topMargin(activity, 4));
        root.addView(ovCard, topMargin(activity, 8));

        // 4. 快捷操作行：教机手一次 / 授权管理 / 数据清理
        LinearLayout actRow = hRow(activity);
        Button teachBtn = smallBtn(activity, activity.getString(R.string.skill_teach_once), ACCENT);
        teachBtn.setOnClickListener(v -> showTeachStartDialog(activity, pairedClients, refresh));
        actRow.addView(teachBtn);

        Button grantBtn = smallBtn(activity, activity.getString(R.string.skill_grants_manage), ACCENT);
        grantBtn.setOnClickListener(v -> showGrantDialog(activity, pairedClients, refresh));
        actRow.addView(grantBtn);

        Button clearBtn = smallBtn(activity, activity.getString(R.string.skill_clear_all), DANGER);
        clearBtn.setOnClickListener(v -> confirmClearAll(activity, refresh));
        actRow.addView(clearBtn);
        root.addView(actRow, topMargin(activity, 10));

        // 5. 技能列表（空库提示 + 按应用分组，分列主屏与虚拟屏）
        if (skills.length() == 0) {
            LinearLayout empty = card(activity);
            empty.addView(label(activity, activity.getString(R.string.skill_empty_title), 14, TEXT, true));
            empty.addView(label(activity, activity.getString(R.string.skill_empty_hint), 12, TEXT_DIM, false), topMargin(activity, 4));
            root.addView(empty, topMargin(activity, 10));
            return;
        }

        Map<String, List<JSONObject>> byApp = new LinkedHashMap<>();
        for (int i = 0; i < skills.length(); i++) {
            JSONObject sk = skills.optJSONObject(i);
            if (sk == null) continue;
            String pkg = sk.optString("app_package", "unknown");
            List<JSONObject> grp = byApp.get(pkg);
            if (grp == null) {
                grp = new ArrayList<>();
                byApp.put(pkg, grp);
            }
            grp.add(sk);
        }

        for (Map.Entry<String, List<JSONObject>> entry : byApp.entrySet()) {
            LinearLayout grpCard = card(activity);
            LinearLayout header = hRow(activity);
            TextView appTitle = label(activity, entry.getKey(), 13, TEXT, true);
            header.addView(appTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            Button delAppBtn = smallBtn(activity, activity.getString(R.string.skill_clear_app), DANGER);
            delAppBtn.setOnClickListener(v -> {
                store.deleteByApp(entry.getKey());
                refresh.run();
            });
            header.addView(delAppBtn);
            grpCard.addView(header);

            for (JSONObject sk : entry.getValue()) {
                String modeLabel = SkillPolicy.DISPLAY_MAIN.equals(sk.optString("display_mode"))
                        ? activity.getString(R.string.skill_display_main)
                        : activity.getString(R.string.skill_display_virtual);
                String stateLabel = localizeState(activity, sk.optString("state"));
                int succ = sk.optInt("recent_success", 0);
                int tot = sk.optInt("recent_total", 0);
                String metricStr = tot > 0
                        ? activity.getString(R.string.skill_recent_20_fmt, succ, tot)
                        : activity.getString(R.string.skill_verifying_label);
                long lastAt = sk.optLong("last_used_at", 0L);
                String timeStr = lastAt > 0 ? DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(new Date(lastAt)) : "-";
                String line = sk.optString("intent") + " (" + sk.optString("page_key") + ") · "
                        + modeLabel + " · " + stateLabel + "\n"
                        + sk.optString("source") + " · " + metricStr + " · " + timeStr;
                TextView rowView = label(activity, line, 12, TEXT_DIM, false);
                rowView.setPadding(0, dp(activity, 8), 0, dp(activity, 4));
                rowView.setOnClickListener(v -> showSkillDetailDialog(activity, sk, refresh));
                grpCard.addView(rowView);
            }
            root.addView(grpCard, topMargin(activity, 8));
        }
    }

    private static void showSkillDetailDialog(Activity activity, JSONObject sk, Runnable refresh) {
        SkillStore store = SkillStore.get(activity);
        String skillId = sk.optString("skill_id");
        StringBuilder sb = new StringBuilder();
        sb.append(activity.getString(R.string.skill_detail_app)).append(": ").append(sk.optString("app_package")).append("\n");
        sb.append(activity.getString(R.string.skill_detail_screen)).append(": ").append(sk.optString("display_mode")).append("\n");
        sb.append(activity.getString(R.string.skill_detail_version)).append(": ").append(sk.optString("app_version", "-")).append("\n");
        sb.append(activity.getString(R.string.skill_detail_state)).append(": ").append(localizeState(activity, sk.optString("state"))).append("\n\n");
        sb.append(activity.getString(R.string.skill_detail_steps)).append(":\n");
        try {
            JSONObject tpl = new JSONObject(sk.optString("template_json", "{}"));
            JSONArray steps = tpl.optJSONArray("steps");
            if (steps != null) {
                for (int i = 0; i < steps.length(); i++) {
                    JSONObject st = steps.optJSONObject(i);
                    if (st != null) {
                        sb.append("  ").append(i + 1).append(". ").append(st.optString("op"));
                        String vf = st.optString("value_from", "");
                        if (!vf.isEmpty()) sb.append(" [var:").append(vf).append("]");
                        sb.append("\n");
                    }
                }
            }
        } catch (Exception ignored) {
        }
        JSONArray fails = sk.optJSONArray("recent_failures");
        if (fails != null && fails.length() > 0) {
            sb.append("\n").append(activity.getString(R.string.skill_detail_failures)).append(": ");
            for (int i = 0; i < fails.length(); i++) {
                JSONObject f = fails.optJSONObject(i);
                if (f != null) {
                    if (i > 0) sb.append(", ");
                    sb.append(f.optString("result_code"));
                }
            }
        }

        AlertDialog.Builder b = new AlertDialog.Builder(activity)
                .setTitle(sk.optString("intent"))
                .setMessage(sb.toString());
        if (SkillPolicy.STATE_ENABLED.equals(sk.optString("state"))) {
            b.setPositiveButton(R.string.skill_action_disable, (d, w) -> {
                store.setSkillState(skillId, SkillPolicy.STATE_DISABLED);
                refresh.run();
            });
        } else {
            b.setPositiveButton(R.string.skill_action_trial_enable, (d, w) -> {
                store.enableSkillByOwner(skillId);
                Toast.makeText(activity, R.string.skill_enabled_toast, Toast.LENGTH_SHORT).show();
                refresh.run();
            });
        }
        if (sk.optBoolean("can_rollback", false)) {
            b.setNeutralButton(R.string.skill_action_rollback, (d, w) -> {
                store.rollbackSkill(skillId);
                refresh.run();
            });
        }
        b.setNegativeButton(R.string.skill_action_delete, (d, w) -> {
            store.deleteSkill(skillId);
            refresh.run();
        });
        b.show();
    }

    private static void showTeachStartDialog(Activity activity, List<String> pairedClients, Runnable refresh) {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int p = dp(activity, 14);
        form.setPadding(p, p, p, p);

        EditText pkgInput = new EditText(activity);
        pkgInput.setHint(R.string.skill_teach_pkg_hint);
        form.addView(pkgInput);

        EditText clientInput = new EditText(activity);
        clientInput.setHint(R.string.skill_teach_client_hint);
        if (pairedClients != null && !pairedClients.isEmpty()) {
            clientInput.setText(pairedClients.get(0));
        }
        form.addView(clientInput);

        CheckBox captureBox = new CheckBox(activity);
        captureBox.setText(R.string.skill_teach_intent_capture);
        form.addView(captureBox);

        new AlertDialog.Builder(activity)
                .setTitle(R.string.skill_teach_once)
                .setView(form)
                .setPositiveButton(R.string.skill_teaching_start, (d, w) -> {
                    String pkg = pkgInput.getText().toString().trim();
                    String client = clientInput.getText().toString().trim();
                    String intent = captureBox.isChecked() ? SkillPolicy.INTENT_NAV_CAPTURE : SkillPolicy.INTENT_SEARCH_LIST;
                    String pageKey = captureBox.isChecked() ? "orders_list" : "search_results";
                    KeyguardManager km = (KeyguardManager) activity.getSystemService(Context.KEYGUARD_SERVICE);
                    boolean locked = km != null && km.isKeyguardLocked();
                    boolean remoteBusy = RpcDispatcher.isRemoteInputBusy() || VirtualDisplayController.get().isActive();
                    String err = TeachingSession.get().start(client, pkg, intent, pageKey, locked, remoteBusy);
                    if (!err.isEmpty()) {
                        Toast.makeText(activity, activity.getString(R.string.skill_action_failed, err), Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(activity, R.string.skill_teaching_started_toast, Toast.LENGTH_SHORT).show();
                    }
                    refresh.run();
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private static void showGrantDialog(Activity activity, List<String> pairedClients, Runnable refresh) {
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int p = dp(activity, 14);
        form.setPadding(p, p, p, p);

        form.addView(label(activity, activity.getString(R.string.skill_capture_leaves_phone_warn), 12, DANGER, false));
        EditText clientInput = new EditText(activity);
        clientInput.setHint(R.string.skill_teach_client_hint);
        if (pairedClients != null && !pairedClients.isEmpty()) clientInput.setText(pairedClients.get(0));
        form.addView(clientInput);

        EditText pkgInput = new EditText(activity);
        pkgInput.setHint(R.string.skill_teach_pkg_hint);
        form.addView(pkgInput);

        CheckBox virtualBox = new CheckBox(activity);
        virtualBox.setText(R.string.skill_display_virtual);
        virtualBox.setChecked(true);
        form.addView(virtualBox);

        CheckBox learnBox = new CheckBox(activity);
        learnBox.setText(R.string.skill_auto_learn_label);
        form.addView(learnBox);

        CheckBox replayBox = new CheckBox(activity);
        replayBox.setText(R.string.skill_auto_replay_label);
        form.addView(replayBox);

        CheckBox ordersCapture = new CheckBox(activity);
        ordersCapture.setText(R.string.skill_capture_orders_list);
        form.addView(ordersCapture);

        CheckBox inboxCapture = new CheckBox(activity);
        inboxCapture.setText(R.string.skill_capture_inbox_list);
        form.addView(inboxCapture);

        new AlertDialog.Builder(activity)
                .setTitle(R.string.skill_grants_manage)
                .setView(form)
                .setPositiveButton(R.string.action_save, (d, w) -> {
                    String cs = clientInput.getText().toString().trim();
                    String pkg = pkgInput.getText().toString().trim();
                    String dm = virtualBox.isChecked() ? SkillPolicy.DISPLAY_VIRTUAL : SkillPolicy.DISPLAY_MAIN;
                    List<String> pages = new ArrayList<>();
                    if (ordersCapture.isChecked()) pages.add("orders_list");
                    if (inboxCapture.isChecked()) pages.add("inbox_list");
                    long ep = SkillStore.get(activity).setGrant(cs, pkg, dm, learnBox.isChecked(), replayBox.isChecked(), pages);
                    if (ep <= 0) {
                        Toast.makeText(activity, activity.getString(R.string.skill_action_failed, "invalid_or_blocked"), Toast.LENGTH_SHORT).show();
                    } else {
                        Toast.makeText(activity, R.string.skill_grant_saved_toast, Toast.LENGTH_SHORT).show();
                    }
                    refresh.run();
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private static void confirmClearAll(Activity activity, Runnable refresh) {
        new AlertDialog.Builder(activity)
                .setTitle(R.string.skill_clear_all)
                .setMessage(R.string.skill_clear_all_confirm)
                .setPositiveButton(R.string.skill_clear_all, (d, w) -> {
                    TeachingSession.get().cancel("cleared_all");
                    SkillStore.get(activity).clearAll();
                    Toast.makeText(activity, R.string.skill_cleared_toast, Toast.LENGTH_SHORT).show();
                    refresh.run();
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private static String localizeState(Context ctx, String state) {
        if (SkillPolicy.STATE_CANDIDATE.equals(state)) return ctx.getString(R.string.skill_state_candidate);
        if (SkillPolicy.STATE_PENDING_VERIFY.equals(state)) return ctx.getString(R.string.skill_state_pending_verify);
        if (SkillPolicy.STATE_READY_TO_ENABLE.equals(state)) return ctx.getString(R.string.skill_state_ready_to_enable);
        if (SkillPolicy.STATE_ENABLED.equals(state)) return ctx.getString(R.string.skill_state_enabled);
        if (SkillPolicy.STATE_NEEDS_RELEARN.equals(state)) return ctx.getString(R.string.skill_state_needs_relearn);
        if (SkillPolicy.STATE_QUARANTINED.equals(state)) return ctx.getString(R.string.skill_state_quarantined);
        return ctx.getString(R.string.skill_state_disabled);
    }

    private static LinearLayout card(Context ctx) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.VERTICAL);
        int p = dp(ctx, 12);
        ll.setPadding(p, p, p, p);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(ctx, 10));
        bg.setColor(CARD);
        bg.setStroke(dp(ctx, 1), STROKE);
        ll.setBackground(bg);
        return ll;
    }

    private static LinearLayout hRow(Context ctx) {
        LinearLayout ll = new LinearLayout(ctx);
        ll.setOrientation(LinearLayout.HORIZONTAL);
        ll.setGravity(Gravity.CENTER_VERTICAL);
        return ll;
    }

    private static LinearLayout switchRow(Context ctx, String title, boolean checked, OnToggle cb) {
        LinearLayout row = hRow(ctx);
        TextView tv = label(ctx, title, 13, TEXT, false);
        row.addView(tv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch sw = new Switch(ctx);
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((btn, isChecked) -> cb.onToggle(isChecked));
        row.addView(sw);
        return row;
    }

    private interface OnToggle {
        void onToggle(boolean checked);
    }

    private static TextView label(Context ctx, String text, int sp, int color, boolean bold) {
        TextView tv = new TextView(ctx);
        tv.setText(text);
        tv.setTextSize(sp);
        tv.setTextColor(color);
        if (bold) tv.setTypeface(null, android.graphics.Typeface.BOLD);
        tv.setEllipsize(TextUtils.TruncateAt.END);
        return tv;
    }

    private static Button smallBtn(Context ctx, String text, int color) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(12);
        b.setTextColor(TEXT);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(ctx, 8));
        bg.setColor(color);
        b.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.rightMargin = dp(ctx, 6);
        b.setLayoutParams(lp);
        int ph = dp(ctx, 10);
        int pv = dp(ctx, 6);
        b.setPadding(ph, pv, ph, pv);
        return b;
    }

    private static LinearLayout.LayoutParams topMargin(Context ctx, int topDp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(ctx, topDp);
        return lp;
    }

    private static int dp(Context ctx, int v) {
        return Math.round(v * ctx.getResources().getDisplayMetrics().density);
    }
}
