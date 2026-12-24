package me.hyunseob.droidpod.skills;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.text.Editable;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import me.hyunseob.droidpod.R;
import me.hyunseob.droidpod.RpcDispatcher;
import me.hyunseob.droidpod.display.VirtualDisplayController;

/**
 * 手机端「技能记忆与教学」管理面板。
 * 面板根视图挂载 R.id.skill_memory_panel，由 PhoneAccessibilityService.isProtectedNode 从远控读屏与截图中排除。
 * 支持直接嵌入设置页一级折叠卡片，也保留弹窗入口；全程通过点选本机已安装应用与助手名称完成授权和教学。
 */
public final class SkillMemoryUi {
    private static final int BG = 0xFF101318;
    private static final int CARD = 0xFF181D24;
    private static final int FIELD_BG = 0xFF141820;
    private static final int STROKE = 0xFF28303C;
    private static final int TEXT = 0xFFF1F5F9;
    private static final int TEXT_DIM = 0xFF94A3B8;
    private static final int GREEN = 0xFF34D399;
    private static final int GRAY = 0xFF64748B;
    private static final int ACCENT = 0xFF3B82F6;
    private static final int DANGER = 0xFFEF4444;

    /** 常用非敏感应用优先排序表，减少用户翻找成本。 */
    private static final List<String> PRIORITY_PACKAGES = Arrays.asList(
            "com.jingdong.app.mall",
            "com.meituan.retail.v.android",
            "com.microsoft.office.outlook",
            "com.taobao.taobao",
            "com.wudaokou.hippo",
            "com.dianping.v1",
            "com.sankuai.meituan",
            "com.samsung.android.app.notes"
    );

    /** 已配对助手选项（对用户展示人类可读名称，底层使用 clientId）。 */
    public static final class ClientOption {
        public final String id;
        public final String label;

        public ClientOption(String id, String label) {
            this.id = id == null ? "" : id.trim();
            this.label = (label == null || label.trim().isEmpty()) ? this.id : label.trim();
        }

        @Override
        public String toString() {
            return label;
        }
    }

    /** 提供当前已配对助手列表的回调，确保每次刷新都读到最新配对状态。 */
    public interface ClientProvider {
        List<ClientOption> getClients();
    }

    private static final class AppItem {
        final String packageName;
        final String label;
        final int priority;

        AppItem(String packageName, String label, int priority) {
            this.packageName = packageName;
            this.label = label;
            this.priority = priority;
        }

        @Override
        public String toString() {
            return label + "\n" + packageName;
        }
    }

    private SkillMemoryUi() {}

    /**
     * 将技能记忆完整管理界面绑定到设置页一级卡片的 body 容器中。
     * 返回刷新函数，供宿主在展开卡片或状态变化时刷新内容。
     */
    public static Runnable bindInlinePanel(Activity activity, LinearLayout host,
                                           ClientProvider clientProvider, Runnable onStatsChanged) {
        host.setId(R.id.skill_memory_panel);
        Runnable[] refresher = new Runnable[1];
        refresher[0] = () -> {
            if (activity == null || activity.isFinishing()) return;
            List<ClientOption> clients = clientProvider != null ? clientProvider.getClients() : Collections.emptyList();
            renderManagerContent(activity, host, clients, () -> {
                refresher[0].run();
                if (onStatsChanged != null) onStatsChanged.run();
            });
        };
        refresher[0].run();
        return refresher[0];
    }

    /** 兼容旧弹窗入口（自动把 clientId 列表包装为 ClientOption）。 */
    public static void showManagerDialog(Activity activity, List<String> pairedClientIds) {
        List<ClientOption> options = new ArrayList<>();
        if (pairedClientIds != null) {
            for (String id : pairedClientIds) {
                if (id != null && !id.trim().isEmpty()) {
                    options.add(new ClientOption(id, id));
                }
            }
        }
        showManagerDialogWithClients(activity, options, null);
    }

    /** 弹窗模式打开技能记忆管理界面。 */
    public static void showManagerDialogWithClients(Activity activity, List<ClientOption> clients,
                                                    Runnable onStatsChanged) {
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
        refresher[0] = () -> {
            renderManagerContent(activity, root, clients, refresher[0]);
            if (onStatsChanged != null) onStatsChanged.run();
        };
        refresher[0].run();

        new AlertDialog.Builder(activity)
                .setTitle(R.string.skill_memory_title)
                .setView(scroll)
                .setPositiveButton(android.R.string.ok, null)
                .show();
    }

    private static void renderManagerContent(Activity activity, LinearLayout root,
                                             List<ClientOption> clients, Runnable refresh) {
        root.removeAllViews();
        SkillStore store = SkillStore.get(activity);
        JSONObject stats = store.getOverviewStats();
        JSONArray grants = store.listGrants();
        JSONArray skills = store.listSkills();

        Map<String, String> clientNameMap = new HashMap<>();
        if (clients != null) {
            for (ClientOption c : clients) {
                if (c != null && !c.id.isEmpty()) clientNameMap.put(c.id, c.label);
            }
        }

        // 0. 简明两步引导
        TextView guide = label(activity, activity.getString(R.string.skill_guide_short), 12, TEXT_DIM, false);
        guide.setLineSpacing(dp(activity, 2), 1f);
        root.addView(guide, topMargin(activity, 2));

        // 1. 教学进行中常驻状态条
        TeachingSession.Snapshot teach = TeachingSession.get().snapshot();
        if (teach.active || teach.readyForReview) {
            LinearLayout banner = card(activity);
            String appLabel = resolveAppLabel(activity, teach.appPackage);
            String title = teach.active
                    ? activity.getString(R.string.skill_teaching_banner_active,
                            appLabel, (int) (teach.remainingMs / 1000L), teach.steps.size())
                    : activity.getString(R.string.skill_teaching_banner_review,
                            appLabel, teach.steps.size());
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
                        showFriendlyError(activity, saved.optString("error_code", "invalid_args"));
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
            root.addView(banner, topMargin(activity, 8));
        }

        // 2. 总开关卡片（统一样式：绿色=开，灰色=关；内置「除禁区外默认授权」一键开关）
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
        boolean defaultAllOn = stats.optBoolean("default_allow_all", false);
        swCard.addView(switchRow(activity, activity.getString(R.string.skill_default_allow_all_label),
                defaultAllOn, checked -> {
                    store.setDefaultAllowNonSensitiveEnabled(checked);
                    refresh.run();
                }), topMargin(activity, 6));
        TextView defaultAllHint = label(activity, activity.getString(R.string.skill_default_allow_all_desc), 11, TEXT_DIM, false);
        defaultAllHint.setLineSpacing(dp(activity, 2), 1f);
        swCard.addView(defaultAllHint, topMargin(activity, 2));
        swCard.addView(switchRow(activity, activity.getString(R.string.skill_default_allow_capture_label),
                stats.optBoolean("default_allow_capture", false), checked -> {
                    if (checked && !store.isDefaultAllowNonSensitiveEnabled()) {
                        store.setDefaultAllowNonSensitiveEnabled(true);
                    }
                    store.setDefaultAllowCaptureEnabled(checked);
                    refresh.run();
                }), topMargin(activity, 6));
        TextView defaultCapWarn = label(activity, activity.getString(R.string.skill_default_allow_capture_warn), 11, DANGER, false);
        defaultCapWarn.setLineSpacing(dp(activity, 2), 1f);
        swCard.addView(defaultCapWarn, topMargin(activity, 2));
        swCard.addView(switchRow(activity, activity.getString(R.string.skill_cross_client_share_label),
                stats.optBoolean("cross_client_share", false), checked -> {
                    store.setCrossClientShareEnabled(checked);
                    refresh.run();
                }), topMargin(activity, 8));
        root.addView(swCard, topMargin(activity, 10));

        // 3. 已授权应用卡片（默认授权开启时简洁展示策略说明，同时支持单应用精细覆盖）
        LinearLayout grantCard = card(activity);
        LinearLayout grantHeader = hRow(activity);
        grantHeader.addView(label(activity, activity.getString(R.string.skill_grants_title), 14, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button addGrantBtn = smallBtn(activity, activity.getString(R.string.skill_add_app_grant), ACCENT);
        addGrantBtn.setOnClickListener(v -> showGrantDialog(activity, clients, null, refresh));
        grantHeader.addView(addGrantBtn);
        grantCard.addView(grantHeader);

        if (defaultAllOn) {
            TextView defaultNotice = label(activity, activity.getString(R.string.skill_grants_default_all_active), 12, GREEN, false);
            defaultNotice.setLineSpacing(dp(activity, 2), 1f);
            grantCard.addView(defaultNotice, topMargin(activity, 6));
        }

        if (grants.length() == 0) {
            if (!defaultAllOn) {
                TextView emptyGrants = label(activity, activity.getString(R.string.skill_grants_empty), 12, TEXT_DIM, false);
                emptyGrants.setLineSpacing(dp(activity, 2), 1f);
                grantCard.addView(emptyGrants, topMargin(activity, 8));
            }
        } else {
            for (int i = 0; i < grants.length(); i++) {
                JSONObject g = grants.optJSONObject(i);
                if (g == null) continue;
                String pkg = g.optString("app_package", "");
                String cs = g.optString("client_scope", "");
                String dm = g.optString("display_mode", SkillPolicy.DISPLAY_VIRTUAL);
                String appName = resolveAppLabel(activity, pkg);
                String clientLabel = clientNameMap.containsKey(cs) ? clientNameMap.get(cs) : cs;
                String screenLabel = SkillPolicy.DISPLAY_MAIN.equals(dm)
                        ? activity.getString(R.string.skill_display_main)
                        : activity.getString(R.string.skill_display_virtual);

                List<String> perms = new ArrayList<>();
                if (g.optBoolean("learn_enabled", false)) perms.add(activity.getString(R.string.skill_grant_perm_learn));
                if (g.optBoolean("replay_enabled", false)) perms.add(activity.getString(R.string.skill_grant_perm_replay));
                JSONArray capPages = g.optJSONArray("capture_pages");
                if (capPages != null && capPages.length() > 0) {
                    perms.add(activity.getString(R.string.skill_grant_perm_capture));
                }
                String permSummary = perms.isEmpty() ? "-" : TextUtils.join(" · ", perms);

                LinearLayout row = hRow(activity);
                row.setPadding(0, dp(activity, 8), 0, dp(activity, 4));
                LinearLayout info = new LinearLayout(activity);
                info.setOrientation(LinearLayout.VERTICAL);
                info.addView(label(activity, appName + " (" + screenLabel + ")", 13, TEXT, true));
                info.addView(label(activity, clientLabel + " · " + permSummary, 11, TEXT_DIM, false), topMargin(activity, 2));
                row.addView(info, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                Button editBtn = smallBtn(activity, activity.getString(R.string.skill_grant_edit), STROKE);
                editBtn.setOnClickListener(v -> showGrantDialog(activity, clients, g, refresh));
                row.addView(editBtn);

                Button rmBtn = smallBtn(activity, activity.getString(R.string.skill_grant_remove), DANGER);
                rmBtn.setOnClickListener(v -> {
                    store.deleteGrant(cs, pkg, dm);
                    Toast.makeText(activity, R.string.skill_grant_removed_toast, Toast.LENGTH_SHORT).show();
                    refresh.run();
                });
                row.addView(rmBtn);
                grantCard.addView(row);
            }
        }
        root.addView(grantCard, topMargin(activity, 10));

        // 4. 概览指标 + 快捷操作（教机手一次 / 一键清空）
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

        LinearLayout actRow = hRow(activity);
        Button teachBtn = smallBtn(activity, activity.getString(R.string.skill_teach_once), ACCENT);
        teachBtn.setOnClickListener(v -> showTeachStartDialog(activity, clients, refresh));
        actRow.addView(teachBtn);

        Button clearBtn = smallBtn(activity, activity.getString(R.string.skill_clear_all), DANGER);
        clearBtn.setOnClickListener(v -> confirmClearAll(activity, refresh));
        actRow.addView(clearBtn);
        ovCard.addView(actRow, topMargin(activity, 10));
        root.addView(ovCard, topMargin(activity, 10));

        // 5. 已学习技能列表（按应用中文名分组）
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
            String appLabel = resolveAppLabel(activity, entry.getKey());
            String title = appLabel.equals(entry.getKey()) ? appLabel : (appLabel + " (" + entry.getKey() + ")");
            TextView appTitle = label(activity, title, 13, TEXT, true);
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
        String pkg = sk.optString("app_package");
        StringBuilder sb = new StringBuilder();
        sb.append(activity.getString(R.string.skill_detail_app)).append(": ")
                .append(resolveAppLabel(activity, pkg)).append(" (").append(pkg).append(")\n");
        sb.append(activity.getString(R.string.skill_detail_screen)).append(": ")
                .append(SkillPolicy.DISPLAY_MAIN.equals(sk.optString("display_mode"))
                        ? activity.getString(R.string.skill_display_main)
                        : activity.getString(R.string.skill_display_virtual)).append("\n");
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

    /** 教机手一次弹窗：点选手机已安装应用 + 下拉选择助手名称，无需手填包名。 */
    private static void showTeachStartDialog(Activity activity, List<ClientOption> clients, Runnable refresh) {
        if (clients == null || clients.isEmpty()) {
            Toast.makeText(activity, R.string.skill_pick_client_none, Toast.LENGTH_LONG).show();
            return;
        }
        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int p = dp(activity, 16);
        form.setPadding(p, p, p, p);

        final String[] selectedPkg = {""};
        Button pickAppBtn = pickerButton(activity, activity.getString(R.string.skill_pick_app_btn));
        pickAppBtn.setOnClickListener(v -> showAppPickerDialog(activity, item -> {
            selectedPkg[0] = item.packageName;
            pickAppBtn.setText(item.label + " (" + item.packageName + ")");
        }));
        form.addView(pickAppBtn);

        form.addView(label(activity, activity.getString(R.string.skill_pick_client_label), 12, TEXT_DIM, true), topMargin(activity, 12));
        Spinner clientSpinner = buildClientSpinner(activity, clients, null);
        form.addView(clientSpinner, topMargin(activity, 4));

        CheckBox captureBox = new CheckBox(activity);
        captureBox.setText(R.string.skill_teach_intent_capture);
        form.addView(captureBox, topMargin(activity, 10));

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.skill_teach_once)
                .setView(form)
                .setPositiveButton(R.string.skill_teaching_start, null)
                .setNegativeButton(R.string.action_cancel, null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String pkg = selectedPkg[0];
            if (pkg.isEmpty()) {
                Toast.makeText(activity, R.string.skill_pick_app_none, Toast.LENGTH_SHORT).show();
                return;
            }
            ClientOption chosen = (ClientOption) clientSpinner.getSelectedItem();
            if (chosen == null || chosen.id.isEmpty()) {
                Toast.makeText(activity, R.string.skill_err_no_client, Toast.LENGTH_SHORT).show();
                return;
            }
            String intent = captureBox.isChecked() ? SkillPolicy.INTENT_NAV_CAPTURE : SkillPolicy.INTENT_SEARCH_LIST;
            String pageKey = captureBox.isChecked() ? "orders_list" : "search_results";
            KeyguardManager km = (KeyguardManager) activity.getSystemService(Context.KEYGUARD_SERVICE);
            boolean locked = km != null && km.isKeyguardLocked();
            boolean remoteBusy = RpcDispatcher.isRemoteInputBusy() || VirtualDisplayController.get().isActive();
            String err = TeachingSession.get().start(chosen.id, pkg, intent, pageKey, locked, remoteBusy);
            if (!err.isEmpty()) {
                showFriendlyError(activity, err);
                return;
            }
            Toast.makeText(activity, R.string.skill_teaching_started_toast, Toast.LENGTH_SHORT).show();
            dialog.dismiss();
            refresh.run();
        });
    }

    /** 新增或编辑应用授权弹窗：新增时支持复选框多选批量授权，编辑时修改单条权限。 */
    private static void showGrantDialog(Activity activity, List<ClientOption> clients,
                                        JSONObject existingGrant, Runnable refresh) {
        List<ClientOption> effectiveClients = new ArrayList<>();
        if (clients != null) effectiveClients.addAll(clients);
        String preClientId = existingGrant != null ? existingGrant.optString("client_scope", "") : "";
        if (!preClientId.isEmpty()) {
            boolean found = false;
            for (ClientOption c : effectiveClients) {
                if (preClientId.equals(c.id)) {
                    found = true;
                    break;
                }
            }
            if (!found) effectiveClients.add(new ClientOption(preClientId, preClientId));
        }
        if (effectiveClients.isEmpty()) {
            Toast.makeText(activity, R.string.skill_pick_client_none, Toast.LENGTH_LONG).show();
            return;
        }

        LinearLayout form = new LinearLayout(activity);
        form.setOrientation(LinearLayout.VERTICAL);
        int p = dp(activity, 16);
        form.setPadding(p, p, p, p);

        final boolean isEdit = existingGrant != null;
        final Set<String> selectedPkgs = new java.util.LinkedHashSet<>();
        if (isEdit) {
            String existPkg = existingGrant.optString("app_package", "");
            if (!existPkg.isEmpty()) selectedPkgs.add(existPkg);
        }

        Button pickAppBtn = pickerButton(activity, formatSelectedAppsSummary(activity, selectedPkgs));
        pickAppBtn.setOnClickListener(v -> {
            if (isEdit) {
                showAppPickerDialog(activity, item -> {
                    selectedPkgs.clear();
                    selectedPkgs.add(item.packageName);
                    pickAppBtn.setText(formatSelectedAppsSummary(activity, selectedPkgs));
                });
            } else {
                showMultiAppPickerDialog(activity, selectedPkgs, updated -> {
                    selectedPkgs.clear();
                    selectedPkgs.addAll(updated);
                    pickAppBtn.setText(formatSelectedAppsSummary(activity, selectedPkgs));
                });
            }
        });
        form.addView(pickAppBtn);

        form.addView(label(activity, activity.getString(R.string.skill_pick_client_label), 12, TEXT_DIM, true), topMargin(activity, 12));
        Spinner clientSpinner = buildClientSpinner(activity, effectiveClients, preClientId);
        form.addView(clientSpinner, topMargin(activity, 4));

        CheckBox virtualBox = new CheckBox(activity);
        virtualBox.setText(R.string.skill_display_virtual);
        boolean initVirtual = existingGrant == null
                || !SkillPolicy.DISPLAY_MAIN.equals(existingGrant.optString("display_mode"));
        virtualBox.setChecked(initVirtual);
        form.addView(virtualBox, topMargin(activity, 8));

        CheckBox learnBox = new CheckBox(activity);
        learnBox.setText(R.string.skill_auto_learn_label);
        learnBox.setChecked(existingGrant == null || existingGrant.optBoolean("learn_enabled", true));
        form.addView(learnBox);

        CheckBox replayBox = new CheckBox(activity);
        replayBox.setText(R.string.skill_auto_replay_label);
        replayBox.setChecked(existingGrant == null || existingGrant.optBoolean("replay_enabled", true));
        form.addView(replayBox);

        form.addView(label(activity, activity.getString(R.string.skill_capture_leaves_phone_warn), 11, DANGER, false), topMargin(activity, 8));

        Set<String> initPages = new HashSet<>();
        if (existingGrant != null) {
            JSONArray arr = existingGrant.optJSONArray("capture_pages");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) initPages.add(arr.optString(i, ""));
            }
        }
        CheckBox ordersCapture = new CheckBox(activity);
        ordersCapture.setText(R.string.skill_capture_orders_list);
        ordersCapture.setChecked(initPages.contains("orders_list"));
        form.addView(ordersCapture);

        CheckBox inboxCapture = new CheckBox(activity);
        inboxCapture.setText(R.string.skill_capture_inbox_list);
        inboxCapture.setChecked(initPages.contains("inbox_list"));
        form.addView(inboxCapture);

        AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.skill_grants_manage)
                .setView(form)
                .setPositiveButton(R.string.action_save, null)
                .setNegativeButton(R.string.action_cancel, null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (selectedPkgs.isEmpty()) {
                Toast.makeText(activity, R.string.skill_pick_app_none, Toast.LENGTH_SHORT).show();
                return;
            }
            ClientOption chosen = (ClientOption) clientSpinner.getSelectedItem();
            if (chosen == null || chosen.id.isEmpty()) {
                Toast.makeText(activity, R.string.skill_err_no_client, Toast.LENGTH_SHORT).show();
                return;
            }
            String dm = virtualBox.isChecked() ? SkillPolicy.DISPLAY_VIRTUAL : SkillPolicy.DISPLAY_MAIN;
            List<String> pages = new ArrayList<>();
            if (ordersCapture.isChecked()) pages.add("orders_list");
            if (inboxCapture.isChecked()) pages.add("inbox_list");

            SkillStore store = SkillStore.get(activity);
            int savedCount = 0;
            String lastErr = "";
            for (String pkg : selectedPkgs) {
                long ep = store.setGrant(chosen.id, pkg, dm, learnBox.isChecked(), replayBox.isChecked(), pages);
                if (ep > 0) {
                    savedCount++;
                } else {
                    lastErr = store.isAppBlocked(pkg) ? "protected_app" : "invalid_or_blocked";
                }
            }
            if (savedCount == 0) {
                showFriendlyError(activity, lastErr.isEmpty() ? "invalid_or_blocked" : lastErr);
                return;
            }
            if (savedCount == 1) {
                Toast.makeText(activity, R.string.skill_grant_saved_toast, Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(activity, activity.getString(R.string.skill_grant_saved_batch_toast, savedCount), Toast.LENGTH_SHORT).show();
            }
            dialog.dismiss();
            refresh.run();
        });
    }

    private static String formatSelectedAppsSummary(Context ctx, Set<String> pkgs) {
        if (pkgs == null || pkgs.isEmpty()) {
            return ctx.getString(R.string.skill_pick_apps_multi_btn);
        }
        List<String> names = new ArrayList<>();
        for (String pkg : pkgs) {
            names.add(resolveAppLabel(ctx, pkg));
            if (names.size() >= 3) break;
        }
        String joined = TextUtils.join("、", names);
        if (pkgs.size() > 3) joined += "…";
        return ctx.getString(R.string.skill_pick_apps_selected_fmt, pkgs.size(), joined);
    }

    private interface OnMultiAppsPicked {
        void onPicked(Set<String> packages);
    }

    /** 复选框多选应用弹窗：支持实时搜索且不丢失已勾选项，自动过滤敏感禁区应用。 */
    private static void showMultiAppPickerDialog(Activity activity, Set<String> initialSelected,
                                                 OnMultiAppsPicked callback) {
        List<AppItem> allApps = loadSelectableApps(activity);
        Set<String> working = new java.util.LinkedHashSet<>();
        if (initialSelected != null) working.addAll(initialSelected);

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(activity, 12);
        box.setPadding(p, p, p, p);

        EditText search = new EditText(activity);
        search.setHint(R.string.skill_pick_app_search_hint);
        search.setSingleLine(true);
        box.addView(search);

        TextView countLabel = label(activity, activity.getString(R.string.skill_pick_apps_count_fmt, working.size()), 12, TEXT_DIM, true);
        box.addView(countLabel, topMargin(activity, 6));

        List<AppItem> filtered = new ArrayList<>(allApps);
        ArrayAdapter<AppItem> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_multiple_choice, filtered);
        ListView listView = new ListView(activity);
        listView.setChoiceMode(ListView.CHOICE_MODE_MULTIPLE);
        listView.setAdapter(adapter);

        Runnable syncChecks = () -> {
            for (int i = 0; i < filtered.size(); i++) {
                listView.setItemChecked(i, working.contains(filtered.get(i).packageName));
            }
            countLabel.setText(activity.getString(R.string.skill_pick_apps_count_fmt, working.size()));
        };
        syncChecks.run();

        TextView emptyView = label(activity, activity.getString(R.string.skill_pick_app_empty), 13, TEXT_DIM, false);
        emptyView.setPadding(p, p, p, p);
        emptyView.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
        box.addView(emptyView);
        box.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 340)));

        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position < 0 || position >= filtered.size()) return;
            String pkg = filtered.get(position).packageName;
            if (listView.isItemChecked(position)) {
                working.add(pkg);
            } else {
                working.remove(pkg);
            }
            countLabel.setText(activity.getString(R.string.skill_pick_apps_count_fmt, working.size()));
        });

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                String q = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                filtered.clear();
                for (AppItem it : allApps) {
                    if (q.isEmpty()
                            || it.label.toLowerCase(Locale.ROOT).contains(q)
                            || it.packageName.toLowerCase(Locale.ROOT).contains(q)) {
                        filtered.add(it);
                    }
                }
                emptyView.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
                adapter.notifyDataSetChanged();
                syncChecks.run();
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });

        new AlertDialog.Builder(activity)
                .setTitle(R.string.skill_pick_app_title)
                .setView(box)
                .setPositiveButton(android.R.string.ok, (d, w) -> callback.onPicked(working))
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private interface OnAppPicked {
        void onPicked(AppItem item);
    }

    /** 弹出带实时搜索框的已安装应用选择器，自动排除微信/支付/银行/本应用等敏感禁区。 */
    private static void showAppPickerDialog(Activity activity, OnAppPicked callback) {
        List<AppItem> allApps = loadSelectableApps(activity);
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = dp(activity, 12);
        box.setPadding(p, p, p, p);

        EditText search = new EditText(activity);
        search.setHint(R.string.skill_pick_app_search_hint);
        search.setSingleLine(true);
        box.addView(search);

        List<AppItem> filtered = new ArrayList<>(allApps);
        ArrayAdapter<AppItem> adapter = new ArrayAdapter<>(activity, android.R.layout.simple_list_item_1, filtered);
        ListView listView = new ListView(activity);
        listView.setAdapter(adapter);
        TextView emptyView = label(activity, activity.getString(R.string.skill_pick_app_empty), 13, TEXT_DIM, false);
        emptyView.setPadding(p, p, p, p);
        emptyView.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
        box.addView(emptyView);
        box.addView(listView, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 340)));

        search.addTextChangedListener(new TextWatcher() {
            @Override
            public void beforeTextChanged(CharSequence s, int start, int count, int after) {}

            @Override
            public void onTextChanged(CharSequence s, int start, int before, int count) {
                String q = s == null ? "" : s.toString().trim().toLowerCase(Locale.ROOT);
                filtered.clear();
                for (AppItem it : allApps) {
                    if (q.isEmpty()
                            || it.label.toLowerCase(Locale.ROOT).contains(q)
                            || it.packageName.toLowerCase(Locale.ROOT).contains(q)) {
                        filtered.add(it);
                    }
                }
                emptyView.setVisibility(filtered.isEmpty() ? View.VISIBLE : View.GONE);
                adapter.notifyDataSetChanged();
            }

            @Override
            public void afterTextChanged(Editable s) {}
        });

        AlertDialog picker = new AlertDialog.Builder(activity)
                .setTitle(R.string.skill_pick_app_title)
                .setView(box)
                .setNegativeButton(R.string.action_cancel, null)
                .create();
        listView.setOnItemClickListener((parent, view, position, id) -> {
            if (position >= 0 && position < filtered.size()) {
                callback.onPicked(filtered.get(position));
                picker.dismiss();
            }
        });
        picker.show();
    }

    /** 扫描桌面可启动应用，自动排除 SkillStore 禁止的敏感与保护包名，常用应用置顶。 */
    private static List<AppItem> loadSelectableApps(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        SkillStore store = SkillStore.get(ctx);
        Intent launch = new Intent(Intent.ACTION_MAIN, null);
        launch.addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> infos;
        try {
            infos = pm.queryIntentActivities(launch, 0);
        } catch (Exception e) {
            infos = Collections.emptyList();
        }
        Map<String, AppItem> unique = new LinkedHashMap<>();
        String selfPkg = ctx.getPackageName();
        for (ResolveInfo ri : infos) {
            if (ri == null || ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (TextUtils.isEmpty(pkg) || pkg.equals(selfPkg) || unique.containsKey(pkg)) continue;
            if (store.isAppBlocked(pkg)) continue;
            CharSequence rawLabel = ri.loadLabel(pm);
            String label = rawLabel != null && rawLabel.length() > 0 ? rawLabel.toString().trim() : pkg;
            int idx = PRIORITY_PACKAGES.indexOf(pkg);
            int prio = idx >= 0 ? idx : 1000;
            unique.put(pkg, new AppItem(pkg, label, prio));
        }
        List<AppItem> out = new ArrayList<>(unique.values());
        Collections.sort(out, (a, b) -> {
            if (a.priority != b.priority) return Integer.compare(a.priority, b.priority);
            return a.label.compareToIgnoreCase(b.label);
        });
        return out;
    }

    /** 通过 PackageManager 将包名转为应用中文名；找不到时回退显示包名。 */
    private static String resolveAppLabel(Context ctx, String pkg) {
        if (TextUtils.isEmpty(pkg)) return "";
        try {
            PackageManager pm = ctx.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence cs = pm.getApplicationLabel(ai);
            if (cs != null && cs.length() > 0) return cs.toString().trim();
        } catch (Exception ignored) {
        }
        return pkg;
    }

    private static Spinner buildClientSpinner(Context ctx, List<ClientOption> clients, String preselectId) {
        Spinner spinner = new Spinner(ctx);
        ArrayAdapter<ClientOption> adapter = new ArrayAdapter<>(ctx, android.R.layout.simple_spinner_item, clients);
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        spinner.setAdapter(adapter);
        if (!TextUtils.isEmpty(preselectId)) {
            for (int i = 0; i < clients.size(); i++) {
                if (preselectId.equals(clients.get(i).id)) {
                    spinner.setSelection(i);
                    break;
                }
            }
        }
        return spinner;
    }

    private static void showFriendlyError(Context ctx, String code) {
        String msg;
        if ("protected_app".equals(code)) {
            msg = ctx.getString(R.string.skill_err_protected_app);
        } else if ("device_locked".equals(code)) {
            msg = ctx.getString(R.string.skill_err_device_locked);
        } else if ("busy".equals(code)) {
            msg = ctx.getString(R.string.skill_err_busy);
        } else if ("teaching_active".equals(code)) {
            msg = ctx.getString(R.string.skill_err_teaching_active);
        } else if ("not_ready".equals(code)) {
            msg = ctx.getString(R.string.skill_err_not_ready);
        } else if ("no_steps".equals(code)) {
            msg = ctx.getString(R.string.skill_err_no_steps);
        } else if ("invalid_or_blocked".equals(code) || "invalid_args".equals(code)) {
            msg = ctx.getString(R.string.skill_err_invalid);
        } else {
            msg = ctx.getString(R.string.skill_action_failed, code);
        }
        Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show();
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
        int[][] states = {{android.R.attr.state_checked}, {}};
        sw.setThumbTintList(new ColorStateList(states, new int[]{GREEN, GRAY}));
        sw.setTrackTintList(new ColorStateList(states, new int[]{0x6634D399, STROKE}));
        sw.setMinHeight(dp(ctx, 44));
        sw.setChecked(checked);
        sw.setOnCheckedChangeListener((btn, isChecked) -> cb.onToggle(isChecked));
        row.addView(sw);
        return row;
    }

    private static Button pickerButton(Context ctx, String text) {
        Button b = new Button(ctx);
        b.setText(text);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTextColor(TEXT);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(ctx, 8));
        bg.setColor(FIELD_BG);
        bg.setStroke(dp(ctx, 1), ACCENT);
        b.setBackground(bg);
        int ph = dp(ctx, 12);
        int pv = dp(ctx, 10);
        b.setPadding(ph, pv, ph, pv);
        return b;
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
