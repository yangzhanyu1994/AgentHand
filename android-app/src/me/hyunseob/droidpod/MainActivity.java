package me.hyunseob.droidpod;

import static me.hyunseob.droidpod.MainUi.DONE;
import static me.hyunseob.droidpod.MainUi.TAB_HOME;
import static me.hyunseob.droidpod.MainUi.TAB_SETTINGS;
import static me.hyunseob.droidpod.MainUi.TODO;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.DatePickerDialog;
import android.app.NotificationManager;
import android.app.TimePickerDialog;
import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PersistableBundle;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.window.OnBackInvokedCallback;
import android.window.OnBackInvokedDispatcher;
import android.widget.ArrayAdapter;
import android.widget.Spinner;
import me.hyunseob.droidpod.calls.AnswerMode;
import me.hyunseob.droidpod.calls.CallCredentialStore;
import me.hyunseob.droidpod.calls.CallHistory;
import me.hyunseob.droidpod.calls.CallManager;
import me.hyunseob.droidpod.calls.CallPolicy;
import me.hyunseob.droidpod.calls.CallSettings;
import me.hyunseob.droidpod.calls.PhoneContacts;
import me.hyunseob.droidpod.calls.ScheduledDialStore;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import me.hyunseob.droidpod.display.VirtualDisplayController;
import me.hyunseob.droidpod.shell.ShellManager;
import org.json.JSONArray;
import org.json.JSONObject;

public class MainActivity extends Activity {
    // Palette tokens shared with tsfunnel/authorize.go (Canon utility standard).
    private static final int BG = 0xFF141619;
    private static final int SURFACE = 0xFF1C2026;
    private static final int SURFACE_ALT = 0xFF1E2227;
    private static final int STROKE = 0xFF2A3038;
    private static final int BUTTON = 0xFF262C34;
    private static final int BUTTON_STROKE = 0xFF353D47;
    private static final int TEXT = 0xFFF1F3F5;
    private static final int TEXT_DIM = 0xFF9AA4B0;
    private static final int HINT = 0xFF8B96A3;

    private static final int GREEN = 0xFF3FB950;
    private static final int GREEN_TEXT = 0xFF56D364;
    private static final int GREEN_PRIMARY = 0xFF1F7A31;
    private static final int GREEN_SURFACE = 0xFF16281E;
    private static final int GREEN_STROKE = 0xFF274835;

    private static final int AMBER = 0xFFD29922;
    private static final int AMBER_TEXT = 0xFFF0B072;
    private static final int AMBER_SURFACE = 0xFF292014;
    private static final int AMBER_STROKE = 0xFF543D1D;

    private static final int BLUE = 0xFF6CB6FF;
    private static final int RED = 0xFFF87171;
    private static final int GRAY = 0xFF8B949E;

    /** Caps content width on tablets and landscape screens so cards and labels stay balanced. */
    private static final int MAX_CONTENT_DP = 600;

    private static final int REQ_NOTIFICATIONS = 1001;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private int refreshTick;
    private final Runnable refresher = new Runnable() {
        @Override
        public void run() {
            // The client count lives in tsfunnel; ask for it every few seconds.
            if (refreshTick++ % 3 == 0) ControlClient.pollControl(MainActivity.this);
            updateUi();
            handler.postDelayed(this, 1000);
        }
    };

    private int activeTab = TAB_HOME;
    private boolean checksExpanded = false;
    private int manualSetupStep = -1;
    private OnBackInvokedCallback backCallback;
    private boolean backCallbackRegistered = false;

    private static final String SEC_NETWORK = "network";
    private static final String SEC_PAIRING = "pairing";
    private static final String SEC_CHECKS = "checks";
    private static final String SEC_CALL = "call";
    private static final String SEC_DISPLAY = "display";
    private static final String SEC_LOCAL_AGENT = "local_agent";
    private static final String SEC_SKILL_MEMORY = "skill_memory";
    private static final String SEC_WEBHOOK = "webhook";
    private static final String SEC_PRIVACY = "privacy";
    private static final String SEC_SCRIPTS = "scripts";
    private static final String SEC_ABOUT = "about";

    /** 当前展开的设置手风琴分组（null 表示全部收起，保持设置页清爽）。 */
    private String openSettingSection = null;
    /** AI 电话设置内「火山凭据、开场白与人设」二级折叠状态。 */
    private boolean callCredsExpanded = false;
    /** 主页最近 AI 通话分类筛选：0=全部, 1=呼入, 2=呼出, 3=计划任务。 */
    private int recentCallFilter = 0;

    // 主页 2×2 仪表板卡片与运行动态单行
    private DashboardTile tileMcp;
    private DashboardTile tileCall;
    private DashboardTile tileCompanion;
    private DashboardTile tileProtect;
    private TextView homeClientStatusText;
    private TextView homeClientHealthBadge;
    private final TextView[] recentCallFilterBtns = new TextView[4];
    private final Map<String, SettingAccordion> accordions = new LinkedHashMap<>();
    private Switch keepScreenSwitch;
    private TextView callCredsArrow;
    private LinearLayout callCredsBody;
    private LinearLayout homeTasksListBox;
    private TextView homeTasksCountBadge;
    private LinearLayout settingsTasksListBox;
    private LinearLayout homeRecentCallsListBox;
    private TextView homeRecentCallsClearBtn;
    private String lastCallTasksSignature = "";
    private String lastRecentCallsSignature = "";
    private CallStatusTile callTilePerms;
    private CallStatusTile callTileCompanion;
    private CallStatusTile callTileAudio;
    private CallStatusTile callTileCreds;
    private TextView callLiveStatusText;
    private TextView aboutBadge;
    private TextView updateStatusText;
    private Button checkUpdateBtn;
    private boolean checkingUpdate;
    private TextView topUpdateBadge;
    private ReleaseCheck.ReleaseInfo availableUpdate;

    // Navigation & top-level containers
    private ScrollView scroll;
    private LinearLayout contentColumn;
    private int keyboardHeight;
    private TextView tabHomeBtn;
    private TextView tabSettingsBtn;
    private LinearLayout setupContainer;
    private LinearLayout homeContainer;
    private LinearLayout settingsContainer;

    // First-run Setup views
    private TextView setupProgressText;
    private View setupRestrictedBox;
    private SetupStep[] setupSteps;
    private TextView tailnetSwitchHint;
    private TextView setupSkipLink;

    // Home views
    private LinearLayout statusBanner;
    private View statusDot;
    private ProgressBar statusSpinner;
    private TextView statusTitle;
    private TextView statusDetail;
    private Button statusActionBtn;
    private LinearLayout warningBanner;
    private TextView warningText;
    private Button warningActionBtn;
    private LinearLayout warningChecksList;
    private String lastMissingChecksSignature = "";
    private TextView codeText;
    private TextView copyCodeLink;
    private TextView regenCodeLink;
    private LinearLayout pairingLockBox;
    private TextView pairingLockText;
    private TextView pairingUnlockLink;
    private TextView urlText;
    private TextView connectionNames;
    private TextView copyUrlLink;
    private TextView shareUrlLink;
    private LinearLayout agentGuide;
    private TextView agentHint;
    private Button setupPromptButton;
    private Button firstPromptButton;
    private TextView clientsText;
    private TextView activityText;
    private Button revokeButton;
    private LinearLayout clientsListBox;
    private String lastClientsSignature = "";
    private final Set<String> revokingClientIds = new HashSet<>();
    private Switch guardSwitch;
    private Switch overlaySwitch;

    // Settings views
    private TextView modeFunnelSeg;
    private TextView modeTailnetSeg;
    private EditText hostInput;
    /** The confirmation for settings that arrived by intent, while it is showing. */
    private AlertDialog pendingSetupDialog;
    /** The activity log, or the question before it is cleared. */
    private AlertDialog activityDialog;
    private TextView webhookBadge;
    private EditText webhookUrlInput;
    private EditText webhookSecretInput;
    private EditText webhookPackagesInput;
    private Button webhookTestButton;
    private TextView webhookStatus;
    private boolean webhookTesting;
    private TextView localAgentBadge;
    private TextView skillMemoryBadge;
    private Runnable skillMemoryRefresher;
    private Switch localAgentSwitch;
    private EditText localAgentUrlInput;
    private EditText localAgentModelInput;
    private EditText localAgentKeyInput;
    private Button localAgentTestButton;
    private TextView localAgentStatusText;
    private boolean localAgentTesting;
    private TextView checksSummaryText;
    private LinearLayout checksListBox;
    private View settingsRestrictedBox;
    private SetupStep[] settingsSteps;
    private TextView scriptsBadge;
    private TextView scriptPolicyDetail;
    private TextView scriptPolicyHint;
    private TextView scriptPolicyChange;
    private LinearLayout scriptTempBox;
    private TextView scriptTempText;
    private LinearLayout scriptsListBox;
    private TextView scriptsEmpty;
    private String lastScriptsSignature = "";
    private TextView vdisplayBadge;
    private TextView callBadge;
    private TextView callCredTestText;
    private Button callTestVolcButton;
    private Switch vdisplaySwitch;
    private Switch fastModeSwitch;
    private Switch autoHealAccSwitch;
    private Button shizukuActionButton;
    private Button rootActionButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setBackgroundDrawable(new ColorDrawable(BG));
        // The recents thumbnail would show the pairing code to anything that
        // can capture the screen while the app switcher is open.
        if (Build.VERSION.SDK_INT >= 33) setRecentsScreenshotEnabled(false);
        else if (Build.VERSION.SDK_INT >= 30) secure(getWindow());

        scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER_HORIZONTAL);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        contentColumn = new LinearLayout(this);
        contentColumn.setOrientation(LinearLayout.VERTICAL);
        root.addView(contentColumn, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // targetSdk 35+ draws edge to edge. Pad the ScrollView for top/side bars
        // and extend bottom padding for gesture bar & IME keyboard.
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int l, t, r, b;
            if (Build.VERSION.SDK_INT >= 30) {
                android.graphics.Insets i = insets.getInsets(WindowInsets.Type.systemBars()
                        | WindowInsets.Type.displayCutout() | WindowInsets.Type.ime());
                l = i.left;
                t = i.top;
                r = i.right;
                b = i.bottom;
            } else {
                l = insets.getSystemWindowInsetLeft();
                t = insets.getSystemWindowInsetTop();
                r = insets.getSystemWindowInsetRight();
                b = insets.getSystemWindowInsetBottom();
            }
            v.setPadding(l, t, r, 0);
            root.setPadding(dp(20), dp(16), dp(20), dp(32) + b);
            keyboardHeight = Build.VERSION.SDK_INT >= 30
                    ? insets.getInsets(WindowInsets.Type.ime()).bottom : (b > dp(160) ? b : 0);
            applyContentMaxWidth(root);
            revealFocusedField();
            return insets;
        });
        root.setPadding(dp(20), dp(16), dp(20), dp(32));
        root.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            if ((r - l) != (or - ol)) applyContentMaxWidth(root);
        });

        contentColumn.addView(buildTopBar());

        setupContainer = buildSetupView();
        homeContainer = buildHomeView();
        settingsContainer = buildSettingsView();

        contentColumn.addView(setupContainer, topMargin(18));
        contentColumn.addView(homeContainer, topMargin(18));
        contentColumn.addView(settingsContainer, topMargin(18));

        if (Build.VERSION.SDK_INT >= 33) {
            backCallback = () -> selectTab(TAB_HOME);
        }

        setContentView(scroll);
        handleIncomingIntent(getIntent());
        BridgeService.ensureStarted(this);
        updateUi();
    }

    /**
     * Keeps a window out of the recents thumbnail on Android 11 and 12, which
     * have no setRecentsScreenshotEnabled but do let a remote client take a
     * screenshot. It also stops the owner's own screenshots of it.
     */
    private static void secure(Window w) {
        w.addFlags(WindowManager.LayoutParams.FLAG_SECURE);
    }

    @Override
    protected void onDestroy() {
        if (pendingSetupDialog != null) pendingSetupDialog.dismiss();
        if (activityDialog != null) activityDialog.dismiss();
        if (topUpdateBadge != null) topUpdateBadge.clearAnimation();
        super.onDestroy();
        syncBackCallback(false);
    }

    private void syncBackCallback(boolean intercept) {
        if (Build.VERSION.SDK_INT < 33 || backCallback == null) return;
        if (intercept && !backCallbackRegistered) {
            getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback);
            backCallbackRegistered = true;
        } else if (!intercept && backCallbackRegistered) {
            getOnBackInvokedDispatcher().unregisterOnBackInvokedCallback(backCallback);
            backCallbackRegistered = false;
        }
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (activeTab == TAB_SETTINGS) {
            selectTab(TAB_HOME);
            return;
        }
        super.onBackPressed();
    }

    // ---- Top bar ----------------------------------------------------------

    private View buildTopBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setMinimumHeight(dp(48));

        ImageView icon = new ImageView(this);
        icon.setImageResource(R.mipmap.ic_launcher);
        icon.setScaleType(ImageView.ScaleType.FIT_CENTER);
        icon.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(30), dp(30));
        ilp.rightMargin = dp(10);
        bar.addView(icon, ilp);

        TextView title = text(getString(R.string.app_name), 20, TEXT, true);
        title.setSingleLine(true);
        bar.addView(title, wrap());

        // 顶部中间弹性容器：检测到新版本时显示呼吸闪烁更新胶囊，点击自动下载并拉起安装器
        LinearLayout midSlot = new LinearLayout(this);
        midSlot.setOrientation(LinearLayout.HORIZONTAL);
        midSlot.setGravity(Gravity.CENTER);
        topUpdateBadge = text("", 11, GREEN_TEXT, true);
        topUpdateBadge.setSingleLine(true);
        topUpdateBadge.setEllipsize(TextUtils.TruncateAt.END);
        topUpdateBadge.setPadding(dp(10), dp(5), dp(10), dp(5));
        GradientDrawable ubg = new GradientDrawable();
        ubg.setCornerRadius(dp(999));
        ubg.setColor(GREEN_SURFACE);
        ubg.setStroke(dp(1), GREEN_STROKE);
        topUpdateBadge.setBackground(ubg);
        topUpdateBadge.setVisibility(View.GONE);
        topUpdateBadge.setOnClickListener(v -> {
            if (availableUpdate != null) {
                openUpdateDownload(availableUpdate);
            }
        });
        midSlot.addView(topUpdateBadge, wrap());
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mlp.leftMargin = dp(6);
        mlp.rightMargin = dp(6);
        bar.addView(midSlot, mlp);

        LinearLayout seg = new LinearLayout(this);
        seg.setOrientation(LinearLayout.HORIZONTAL);
        seg.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable segBg = new GradientDrawable();
        segBg.setCornerRadius(dp(10));
        segBg.setColor(SURFACE_ALT);
        segBg.setStroke(dp(1), STROKE);
        seg.setBackground(segBg);

        tabHomeBtn = segTab(getString(R.string.tab_home));
        tabHomeBtn.setOnClickListener(v -> selectTab(TAB_HOME));
        tabSettingsBtn = segTab(getString(R.string.tab_settings));
        tabSettingsBtn.setOnClickListener(v -> selectTab(TAB_SETTINGS));

        seg.addView(tabHomeBtn);
        LinearLayout.LayoutParams slp = wrap();
        slp.leftMargin = dp(2);
        seg.addView(tabSettingsBtn, slp);
        bar.addView(seg, wrap());
        return bar;
    }

    private TextView segTab(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(38));
        t.setPadding(dp(14), dp(8), dp(14), dp(8));
        return t;
    }

    private void selectTab(int tab) {
        if (activeTab == tab) return;
        activeTab = tab;
        syncBackCallback(activeTab == TAB_SETTINGS);
        scroll.scrollTo(0, 0);
        updateUi();
    }

    /** 切换至设置页并自动展开、滚动定位到指定配置分组（供主页 2×2 仪表板卡片直达使用）。 */
    private void openSettingsSection(String key) {
        openSettingSection = key;
        checksExpanded = SEC_CHECKS.equals(key);
        if (activeTab != TAB_SETTINGS) {
            activeTab = TAB_SETTINGS;
            syncBackCallback(true);
        }
        updateUi();
        scroll.post(() -> {
            SettingAccordion acc = accordions.get(key);
            if (acc == null) return;
            Rect r = new Rect(0, 0, acc.card.getWidth(), acc.card.getHeight());
            scroll.offsetDescendantRectToMyCoords(acc.card, r);
            scroll.smoothScrollTo(0, Math.max(0, r.top - dp(12)));
        });
    }

    private void toggleSettingsSection(String key) {
        openSettingSection = key.equals(openSettingSection) ? null : key;
        checksExpanded = SEC_CHECKS.equals(openSettingSection);
        updateUi();
    }

    // ---- First-Run Setup View --------------------------------------------

    private LinearLayout buildSetupView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(text(getString(R.string.setup_title), 18, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        setupProgressText = text("", 13, TEXT_DIM, true);
        header.addView(setupProgressText, wrap());
        container.addView(header);

        TextView intro = text(getString(R.string.setup_intro),
                13, TEXT_DIM, false);
        intro.setLineSpacing(dp(2), 1f);
        container.addView(intro, topMargin(4));

        setupRestrictedBox = buildRestrictedHint();
        container.addView(setupRestrictedBox, topMargin(14));

        String[] titles = {
            getString(R.string.setup_step_notifications_initial),
            getString(R.string.setup_step_accessibility_initial),
            getString(R.string.setup_step_notification_access_initial),
            getString(R.string.setup_step_battery_initial),
            getString(R.string.setup_step_tailscale_initial)
        };
        setupSteps = new SetupStep[titles.length];
        for (int i = 0; i < titles.length; i++) {
            final int idx = i;
            setupSteps[i] = new SetupStep(i + 1, titles[i], () -> {
                manualSetupStep = (manualSetupStep == idx) ? -1 : idx;
                updateUi();
            });
            container.addView(setupSteps[i].view, topMargin(10));
        }

        tailnetSwitchHint = text(getString(R.string.setup_tailnet_switch_hint),
                12, BLUE, true);
        tailnetSwitchHint.setPadding(dp(16), dp(12), dp(16), dp(12));
        tailnetSwitchHint.setMinHeight(dp(48));
        tailnetSwitchHint.setGravity(Gravity.CENTER_VERTICAL);
        tailnetSwitchHint.setOnClickListener(v -> selectTab(TAB_SETTINGS));
        container.addView(tailnetSwitchHint, topMargin(6));

        setupSkipLink = text(getString(R.string.setup_continue_without_all), 12, BLUE, true);
        setupSkipLink.setPadding(dp(16), dp(12), dp(16), dp(12));
        setupSkipLink.setMinHeight(dp(48));
        setupSkipLink.setGravity(Gravity.CENTER_VERTICAL);
        setupSkipLink.setOnClickListener(v -> {
            getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).edit()
                    .putBoolean(Prefs.KEY_SETUP_COMPLETED, true).apply();
            manualSetupStep = -1;
            updateUi();
        });
        setupSkipLink.setVisibility(View.GONE);
        container.addView(setupSkipLink, topMargin(2));

        return container;
    }

    private void applyContentMaxWidth(View parent) {
        int available = parent.getWidth() - parent.getPaddingLeft() - parent.getPaddingRight();
        if (available <= 0) {
            available = getResources().getDisplayMetrics().widthPixels - dp(40);
        }
        int target = Math.min(available, dp(MAX_CONTENT_DP));
        ViewGroup.LayoutParams lp = contentColumn.getLayoutParams();
        if (lp != null && lp.width != target) {
            lp.width = target;
            contentColumn.setLayoutParams(lp);
        }
    }

    // ---- Home View (Live / Paused Dashboard) -----------------------------

    private LinearLayout buildHomeView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // 1) Status Hero Banner
        statusBanner = new LinearLayout(this);
        statusBanner.setOrientation(LinearLayout.HORIZONTAL);
        statusBanner.setGravity(Gravity.CENTER_VERTICAL);
        statusBanner.setPadding(dp(18), dp(16), dp(18), dp(16));

        LinearLayout statusCol = new LinearLayout(this);
        statusCol.setOrientation(LinearLayout.VERTICAL);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        statusDot = new View(this);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(GREEN_TEXT);
        statusDot.setBackground(dotBg);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dlp.rightMargin = dp(8);
        titleRow.addView(statusDot, dlp);

        statusSpinner = makeSpinner(GREEN_TEXT);
        LinearLayout.LayoutParams splp = new LinearLayout.LayoutParams(dp(15), dp(15));
        splp.rightMargin = dp(8);
        statusSpinner.setVisibility(View.GONE);
        titleRow.addView(statusSpinner, splp);

        statusTitle = text("", 16, GREEN_TEXT, true);
        titleRow.addView(statusTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        statusDetail = text("", 13, TEXT_DIM, false);
        statusDetail.setLineSpacing(dp(2), 1f);
        statusCol.addView(titleRow);
        statusCol.addView(statusDetail, topMargin(3));

        statusActionBtn = button(getString(R.string.action_pause), false);
        statusBanner.addView(statusCol, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams alp = wrap();
        alp.leftMargin = dp(12);
        statusBanner.addView(statusActionBtn, alp);
        container.addView(statusBanner);

        // 2) Inline Warning / Persistent Setup Checklist Banner (shown when permissions drop, key nears expiry, or OS killed app)
        warningBanner = new LinearLayout(this);
        warningBanner.setOrientation(LinearLayout.VERTICAL);
        warningBanner.setPadding(dp(16), dp(12), dp(14), dp(12));
        GradientDrawable wbg = new GradientDrawable();
        wbg.setCornerRadius(dp(12));
        wbg.setColor(AMBER_SURFACE);
        wbg.setStroke(dp(1), AMBER_STROKE);
        warningBanner.setBackground(wbg);

        LinearLayout warningHeader = new LinearLayout(this);
        warningHeader.setOrientation(LinearLayout.HORIZONTAL);
        warningHeader.setGravity(Gravity.CENTER_VERTICAL);

        warningText = text("", 13, AMBER_TEXT, true);
        warningText.setLineSpacing(dp(2), 1f);
        warningActionBtn = button(getString(R.string.action_checks), false);
        warningActionBtn.setOnClickListener(v -> openSettingsSection(SEC_CHECKS));
        warningHeader.addView(warningText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams flp = wrap();
        flp.leftMargin = dp(10);
        warningHeader.addView(warningActionBtn, flp);
        warningBanner.addView(warningHeader);

        warningChecksList = new LinearLayout(this);
        warningChecksList.setOrientation(LinearLayout.VERTICAL);
        warningChecksList.setVisibility(View.GONE);
        warningBanner.addView(warningChecksList, topMargin(8));
        container.addView(warningBanner, topMargin(12));

        // 3) 2×2 核心子系统运行态势仪表板（点击任意卡片直达对应设置分组）
        LinearLayout overviewHeader = new LinearLayout(this);
        overviewHeader.setOrientation(LinearLayout.HORIZONTAL);
        overviewHeader.setGravity(Gravity.CENTER_VERTICAL);
        overviewHeader.setPadding(dp(2), 0, dp(2), 0);
        overviewHeader.addView(text(getString(R.string.dash_section_overview), 12, TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        overviewHeader.addView(text(getString(R.string.dash_section_hint), 11, BLUE, false), wrap());
        container.addView(overviewHeader, topMargin(14));

        tileMcp = new DashboardTile(getString(R.string.dash_tile_mcp), () -> openSettingsSection(SEC_NETWORK));
        tileCall = new DashboardTile(getString(R.string.dash_tile_call), () -> openSettingsSection(SEC_CALL));
        tileCompanion = new DashboardTile(getString(R.string.dash_tile_companion), () -> openSettingsSection(SEC_DISPLAY));
        tileProtect = new DashboardTile(getString(R.string.dash_tile_protect), () -> openSettingsSection(SEC_PRIVACY));

        container.addView(tileRow(tileMcp.box, tileCall.box), topMargin(8));
        container.addView(tileRow(tileCompanion.box, tileProtect.box), topMargin(10));

        // 4) 电话任务卡片（已安排的来电接听任务 + 预约外呼任务，支持新建/停用/修改/取消）
        LinearLayout tasksCard = card();
        LinearLayout tasksHead = new LinearLayout(this);
        tasksHead.setOrientation(LinearLayout.HORIZONTAL);
        tasksHead.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout tasksTitleWrap = new LinearLayout(this);
        tasksTitleWrap.setOrientation(LinearLayout.HORIZONTAL);
        tasksTitleWrap.setGravity(Gravity.CENTER_VERTICAL);
        tasksTitleWrap.addView(text(getString(R.string.dash_tasks_title), 15, TEXT, true), wrap());
        homeTasksCountBadge = text("", 11, TEXT_DIM, true);
        LinearLayout.LayoutParams tcbLp = wrap();
        tcbLp.leftMargin = dp(8);
        tasksTitleWrap.addView(homeTasksCountBadge, tcbLp);
        tasksHead.addView(tasksTitleWrap, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button newTaskBtn = button(getString(R.string.call_task_new_short), false);
        newTaskBtn.setTextSize(12);
        newTaskBtn.setMinHeight(dp(34));
        newTaskBtn.setMinimumHeight(dp(34));
        newTaskBtn.setPadding(dp(12), dp(4), dp(12), dp(4));
        newTaskBtn.setOnClickListener(v -> showCreateCallTaskChooser());
        tasksHead.addView(newTaskBtn, wrap());
        tasksCard.addView(tasksHead);

        homeTasksListBox = new LinearLayout(this);
        homeTasksListBox.setOrientation(LinearLayout.VERTICAL);
        tasksCard.addView(homeTasksListBox, topMargin(10));
        container.addView(tasksCard, topMargin(12));

        // 5) 最近 AI 通话记录卡片（按全部 / 呼入 / 呼出 / 计划任务分类，显示日期时间，点击看完整逐字稿）
        LinearLayout recentCallsCard = card();
        LinearLayout recentHead = new LinearLayout(this);
        recentHead.setOrientation(LinearLayout.HORIZONTAL);
        recentHead.setGravity(Gravity.CENTER_VERTICAL);
        recentHead.addView(text(getString(R.string.dash_recent_calls_title), 15, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        homeRecentCallsClearBtn = inlineAction(getString(R.string.action_clear), RED, true);
        homeRecentCallsClearBtn.setVisibility(View.GONE);
        homeRecentCallsClearBtn.setOnClickListener(v -> confirmClearCallHistory());
        recentHead.addView(homeRecentCallsClearBtn, wrap());
        recentCallsCard.addView(recentHead);

        LinearLayout filterRow = new LinearLayout(this);
        filterRow.setOrientation(LinearLayout.HORIZONTAL);
        filterRow.setGravity(Gravity.CENTER_VERTICAL);
        int[] filterLabels = {
            R.string.call_filter_all,
            R.string.call_filter_incoming,
            R.string.call_filter_outgoing,
            R.string.call_filter_task
        };
        for (int idx = 0; idx < filterLabels.length; idx++) {
            final int filterVal = idx;
            TextView chip = new TextView(this);
            chip.setText(filterLabels[idx]);
            chip.setTextSize(12);
            chip.setGravity(Gravity.CENTER);
            chip.setPadding(dp(11), dp(5), dp(11), dp(5));
            chip.setOnClickListener(v -> {
                if (recentCallFilter != filterVal) {
                    recentCallFilter = filterVal;
                    styleRecentCallFilters();
                    refreshRecentCallsUi(true);
                }
            });
            recentCallFilterBtns[idx] = chip;
            LinearLayout.LayoutParams clp = wrap();
            if (idx > 0) clp.leftMargin = dp(6);
            filterRow.addView(chip, clp);
        }
        styleRecentCallFilters();
        recentCallsCard.addView(filterRow, topMargin(8));

        homeRecentCallsListBox = new LinearLayout(this);
        homeRecentCallsListBox.setOrientation(LinearLayout.VERTICAL);
        recentCallsCard.addView(homeRecentCallsListBox, topMargin(10));
        container.addView(recentCallsCard, topMargin(12));

        // 6) 运行动态卡片（第一行单行显示已连接客户端与状态，点击进设置配对/撤销；第二行显示最近活动中文摘要）
        LinearLayout accessCard = card();
        accessCard.addView(text(getString(R.string.dash_activity_card_title), 15, TEXT, true));

        LinearLayout runtimeRow = new LinearLayout(this);
        runtimeRow.setOrientation(LinearLayout.HORIZONTAL);
        runtimeRow.setGravity(Gravity.CENTER_VERTICAL);
        runtimeRow.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable rtBg = new GradientDrawable();
        rtBg.setCornerRadius(dp(10));
        rtBg.setColor(BG);
        rtBg.setStroke(dp(1), STROKE);
        runtimeRow.setBackground(rtBg);
        runtimeRow.setOnClickListener(v -> openSettingsSection(SEC_PAIRING));

        homeClientStatusText = text("", 13, TEXT, true);
        homeClientStatusText.setSingleLine(true);
        homeClientStatusText.setEllipsize(TextUtils.TruncateAt.END);
        runtimeRow.addView(homeClientStatusText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        homeClientHealthBadge = pillTag("", GREEN_SURFACE, GREEN_TEXT);
        LinearLayout.LayoutParams hblp = wrap();
        hblp.leftMargin = dp(8);
        runtimeRow.addView(homeClientHealthBadge, hblp);

        TextView rtArrow = text("▸", 13, TEXT_DIM, true);
        LinearLayout.LayoutParams rtalp = wrap();
        rtalp.leftMargin = dp(8);
        runtimeRow.addView(rtArrow, rtalp);
        accessCard.addView(runtimeRow, topMargin(10));

        addDivider(accessCard, 12);

        activityText = text("", 12, TEXT_DIM, false);
        activityText.setLineSpacing(dp(2), 1f);
        activityText.setId(R.id.activity_log);
        TextView viewActivity = inlineAction(getString(R.string.action_view), BLUE, true);
        viewActivity.setOnClickListener(v -> showActivity());
        accessCard.addView(settingRow(getString(R.string.activity_title), activityText, viewActivity), topMargin(12));
        container.addView(accessCard, topMargin(12));
        return container;
    }

    // ---- Settings View ---------------------------------------------------

    private LinearLayout buildSettingsView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);
        accordions.clear();

        // 分区一：核心连接
        container.addView(settingsGroupHeader(getString(R.string.settings_group_core)), topMargin(0));

        // 1) 网络与 Tailscale
        SettingAccordion netAcc = addAccordion(SEC_NETWORK, getString(R.string.settings_network_title));
        LinearLayout netBody = netAcc.body;

        LinearLayout modeRow = new LinearLayout(this);
        modeRow.setOrientation(LinearLayout.HORIZONTAL);
        modeRow.setPadding(dp(3), dp(3), dp(3), dp(3));
        GradientDrawable mbg = new GradientDrawable();
        mbg.setCornerRadius(dp(10));
        mbg.setColor(BG);
        mbg.setStroke(dp(1), STROKE);
        modeRow.setBackground(mbg);

        modeFunnelSeg = modeSegment(getString(R.string.mode_public_funnel));
        modeFunnelSeg.setOnClickListener(v -> switchMode(Prefs.MODE_FUNNEL));
        modeTailnetSeg = modeSegment(getString(R.string.mode_tailnet_only));
        modeTailnetSeg.setOnClickListener(v -> switchMode(Prefs.MODE_TAILNET));
        modeRow.addView(modeFunnelSeg, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        mlp.leftMargin = dp(4);
        modeRow.addView(modeTailnetSeg, mlp);
        netBody.addView(modeRow, topMargin(2));

        TextView modeHint = text(getString(R.string.settings_network_mode_hint), 12, TEXT_DIM, false);
        modeHint.setLineSpacing(dp(2), 1f);
        netBody.addView(modeHint, topMargin(8));

        addDivider(netBody, 14);
        netBody.addView(text(getString(R.string.settings_hostname_label), 13, TEXT_DIM, true), topMargin(12));

        SharedPreferences sp = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE);
        hostInput = field(sp.getString(Prefs.KEY_HOSTNAME, Prefs.DEFAULT_HOSTNAME), "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        Button saveHost = button(getString(R.string.action_save_and_restart), false);
        saveHost.setOnClickListener(v -> saveHostname());

        LinearLayout hostRow = new LinearLayout(this);
        hostRow.setGravity(Gravity.CENTER_VERTICAL);
        hostRow.addView(hostInput, new LinearLayout.LayoutParams(0, dp(48), 1f));
        LinearLayout.LayoutParams hlp = wrap();
        hlp.leftMargin = dp(8);
        hostRow.addView(saveHost, hlp);
        netBody.addView(hostRow, topMargin(8));

        addDivider(netBody, 14);
        TextView resetDesc = text(getString(R.string.settings_reset_tailscale_desc), 12, TEXT_DIM, false);
        resetDesc.setLineSpacing(dp(2), 1f);
        Button resetTailscale = dangerButton(getString(R.string.action_reset));
        resetTailscale.setOnClickListener(v -> confirmResetTailscale());
        netBody.addView(settingRow(getString(R.string.settings_reset_tailscale_title), resetDesc, resetTailscale),
                topMargin(12));
        container.addView(netAcc.card, topMargin(8));

        // 1.5) 配对与客户端管理（配对码、MCP 地址、已授权客户端与撤销操作集中在此）
        SettingAccordion pairAcc = addAccordion(SEC_PAIRING, getString(R.string.settings_pairing_title));
        LinearLayout pairBody = pairAcc.body;

        clientsText = text("", 13, TEXT_DIM, false);
        clientsText.setLineSpacing(dp(2), 1f);
        revokeButton = dangerButton(getString(R.string.action_revoke_all));
        revokeButton.setOnClickListener(v -> confirmRevokeAll());
        pairBody.addView(settingRow(getString(R.string.clients_label), clientsText, revokeButton), topMargin(4));

        clientsListBox = new LinearLayout(this);
        clientsListBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable clBg = new GradientDrawable();
        clBg.setCornerRadius(dp(10));
        clBg.setColor(BG);
        clBg.setStroke(dp(1), STROKE);
        clientsListBox.setBackground(clBg);
        clientsListBox.setVisibility(View.GONE);
        pairBody.addView(clientsListBox, topMargin(10));

        addDivider(pairBody, 14);

        LinearLayout codeHeader = new LinearLayout(this);
        codeHeader.setGravity(Gravity.CENTER_VERTICAL);
        codeHeader.addView(text(getString(R.string.pairing_code_label), 13, TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        copyCodeLink = inlineAction(getString(R.string.action_copy), BLUE, false);
        copyCodeLink.setOnClickListener(v -> copy(getString(R.string.pairing_code_label), Prefs.getPairingCode(this), true));
        regenCodeLink = inlineAction(getString(R.string.action_new), BLUE, true);
        regenCodeLink.setOnClickListener(v -> {
            Prefs.rotatePairingCode(this);
            updateUi();
            Toast.makeText(this, R.string.toast_code_rotated, Toast.LENGTH_SHORT).show();
        });
        codeHeader.addView(copyCodeLink, wrap());
        codeHeader.addView(regenCodeLink, wrap());
        pairBody.addView(codeHeader, topMargin(10));

        codeText = text("", 32, TEXT, false);
        codeText.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        codeText.setLetterSpacing(0.06f);
        codeText.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        pairBody.addView(codeText, topMargin(2));

        TextView codeHint = text(getString(R.string.pairing_code_hint), 12, TEXT_DIM, false);
        codeHint.setLineSpacing(dp(2), 1f);
        pairBody.addView(codeHint, topMargin(6));

        pairingLockBox = new LinearLayout(this);
        pairingLockBox.setGravity(Gravity.CENTER_VERTICAL);
        pairingLockText = text("", 12, AMBER_TEXT, true);
        pairingLockText.setLineSpacing(dp(2), 1f);
        pairingLockBox.addView(pairingLockText,
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        pairingUnlockLink = inlineAction(getString(R.string.action_unlock), BLUE, true);
        pairingUnlockLink.setOnClickListener(v -> unlockPairing());
        pairingLockBox.addView(pairingUnlockLink, wrap());
        pairingLockBox.setVisibility(View.GONE);
        pairBody.addView(pairingLockBox, topMargin(6));

        addDivider(pairBody, 14);

        LinearLayout urlHeader = new LinearLayout(this);
        urlHeader.setGravity(Gravity.CENTER_VERTICAL);
        urlHeader.addView(text(getString(R.string.mcp_url_label), 13, TEXT_DIM, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        copyUrlLink = inlineAction(getString(R.string.action_copy), BLUE, false);
        copyUrlLink.setOnClickListener(v -> copy(getString(R.string.mcp_url_label), BridgeState.get().mcpUrl, false));
        shareUrlLink = inlineAction(getString(R.string.action_share), BLUE, true);
        shareUrlLink.setOnClickListener(v -> {
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_TEXT, BridgeState.get().mcpUrl);
            startActivity(Intent.createChooser(send, getString(R.string.mcp_url_share_title)));
        });
        urlHeader.addView(copyUrlLink, wrap());
        urlHeader.addView(shareUrlLink, wrap());
        pairBody.addView(urlHeader, topMargin(10));

        connectionNames = text("", 15, TEXT, false);
        connectionNames.setTypeface(Typeface.MONOSPACE);
        connectionNames.setLineSpacing(dp(4), 1f);
        pairBody.addView(connectionNames, topMargin(6));

        urlText = text("", 13, TEXT, false);
        urlText.setTypeface(Typeface.MONOSPACE);
        urlText.setTextIsSelectable(true);
        urlText.setLineSpacing(dp(2), 1f);
        pairBody.addView(urlText, topMargin(2));

        agentGuide = new LinearLayout(this);
        agentGuide.setOrientation(LinearLayout.VERTICAL);
        addDivider(agentGuide, 14);
        agentHint = text("", 13, TEXT_DIM, false);
        agentHint.setLineSpacing(dp(2), 1f);
        agentGuide.addView(agentHint, topMargin(12));
        firstPromptButton = button(getString(R.string.action_copy_first_prompt), true);
        setupPromptButton = button(getString(R.string.action_copy_setup_prompt), false);
        agentGuide.addView(firstPromptButton, topMargin(10));
        agentGuide.addView(setupPromptButton, topMargin(10));
        pairBody.addView(agentGuide);

        container.addView(pairAcc.card, topMargin(10));

        // 2) 系统检查与权限
        SettingAccordion checksAcc = addAccordion(SEC_CHECKS, getString(R.string.settings_checks_title));
        checksSummaryText = checksAcc.badge;
        checksListBox = checksAcc.body;

        settingsRestrictedBox = buildRestrictedHint();
        checksListBox.addView(settingsRestrictedBox, topMargin(4));

        String[] titles = {
            getString(R.string.setup_step_notifications_title),
            getString(R.string.setup_step_accessibility_title),
            getString(R.string.setup_step_notification_access_title),
            getString(R.string.setup_step_battery_title),
            getString(R.string.ts_step_title_funnel)
        };
        settingsSteps = new SetupStep[titles.length];
        for (int i = 0; i < titles.length; i++) {
            settingsSteps[i] = new SetupStep(i + 1, titles[i], null);
            checksListBox.addView(settingsSteps[i].view, topMargin(10));
        }
        container.addView(checksAcc.card, topMargin(10));

        // 分区二：能力模块
        container.addView(settingsGroupHeader(getString(R.string.settings_group_modules)), topMargin(18));

        // 3) AI 电话代接
        SettingAccordion callAcc = addAccordion(SEC_CALL, getString(R.string.settings_call_title));
        callBadge = callAcc.badge;
        buildCallSettingsBody(callAcc.body);
        container.addView(callAcc.card, topMargin(8));

        // 4) 伴侣与虚拟屏
        SettingAccordion displayAcc = addAccordion(SEC_DISPLAY, getString(R.string.settings_vdisplay_title));
        vdisplayBadge = displayAcc.badge;
        buildVirtualDisplayBody(displayAcc.body);
        container.addView(displayAcc.card, topMargin(10));

        // 4.5) 本地极速代理（phone_agent）
        SettingAccordion agentAcc = addAccordion(SEC_LOCAL_AGENT, getString(R.string.settings_local_agent_title));
        localAgentBadge = agentAcc.badge;
        buildLocalAgentBody(agentAcc.body);
        container.addView(agentAcc.card, topMargin(10));

        // 4.6) 技能记忆与教学（独立一级板块，体容器挂 R.id.skill_memory_panel 受远控保护）
        SettingAccordion skillAcc = addAccordion(SEC_SKILL_MEMORY, getString(R.string.skill_memory_manage_btn));
        skillMemoryBadge = skillAcc.badge;
        skillMemoryRefresher = me.hyunseob.droidpod.skills.SkillMemoryUi.bindInlinePanel(
                this, skillAcc.body, this::buildSkillClientOptions, this::updateSkillMemoryUi);
        container.addView(skillAcc.card, topMargin(10));

        // 5) 通知 Webhook
        SettingAccordion hookAcc = addAccordion(SEC_WEBHOOK, getString(R.string.settings_webhook_title));
        webhookBadge = hookAcc.badge;
        LinearLayout hookBody = hookAcc.body;

        TextView hookDesc = text(getString(R.string.settings_webhook_desc), 12, TEXT_DIM, false);
        hookDesc.setLineSpacing(dp(2), 1f);
        hookBody.addView(hookDesc, topMargin(2));

        hookBody.addView(text(getString(R.string.settings_webhook_url_label), 13, TEXT_DIM, true), topMargin(12));
        // Visible-password keeps the URL readable here while PhoneAccessibilityService
        // treats it as a password field and never reads it back to remote clients.
        webhookUrlInput = field(Prefs.webhookUrl(this), getString(R.string.settings_webhook_url_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookBody.addView(webhookUrlInput, fieldParams());

        hookBody.addView(text(getString(R.string.settings_webhook_secret_label), 13, TEXT_DIM, true), topMargin(12));
        webhookSecretInput = field(Prefs.webhookSecret(this), getString(R.string.settings_webhook_secret_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        hookBody.addView(webhookSecretInput, fieldParams());

        hookBody.addView(text(getString(R.string.settings_webhook_packages_label), 13, TEXT_DIM, true), topMargin(12));
        webhookPackagesInput = field(Prefs.webhookPackages(this), getString(R.string.settings_webhook_packages_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookBody.addView(webhookPackagesInput, fieldParams());
        hookBody.addView(text(getString(R.string.settings_webhook_packages_desc), 12, TEXT_DIM, false),
                topMargin(6));

        Button saveHook = button(getString(R.string.action_save), false);
        saveHook.setOnClickListener(v -> saveWebhook(true));
        webhookTestButton = button(getString(R.string.action_send_test), false);
        webhookTestButton.setOnClickListener(v -> sendTestWebhook());
        hookBody.addView(buttonRow(saveHook, webhookTestButton), topMargin(14));

        webhookStatus = text("", 12, TEXT_DIM, false);
        webhookStatus.setLineSpacing(dp(2), 1f);
        hookBody.addView(webhookStatus, topMargin(10));
        container.addView(hookAcc.card, topMargin(10));

        // 分区三：安全与高级
        container.addView(settingsGroupHeader(getString(R.string.settings_group_security)), topMargin(18));

        // 6) 隐私保护与显示（整合敏感应用保护 + 悬浮指示器 + 屏幕常亮）
        SettingAccordion privacyAcc = addAccordion(SEC_PRIVACY, getString(R.string.settings_privacy_title));
        LinearLayout privacyBody = privacyAcc.body;
        int[][] states = {{android.R.attr.state_checked}, {}};

        TextView guardDesc = text(getString(R.string.guard_desc), 12, TEXT_DIM, false);
        guardDesc.setLineSpacing(dp(2), 1f);
        guardSwitch = new Switch(this);
        guardSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        guardSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        guardSwitch.setMinHeight(dp(48));
        guardSwitch.setChecked(Prefs.sensitiveGuardEnabled(this));
        guardSwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setSensitiveGuard(this, on);
            Toast.makeText(this, on ? R.string.toast_guard_on : R.string.toast_guard_off, Toast.LENGTH_SHORT).show();
            updateUi();
        });
        guardSwitch.setContentDescription(getString(R.string.guard_title));
        privacyBody.addView(settingRow(getString(R.string.guard_title), guardDesc, guardSwitch), topMargin(2));

        addDivider(privacyBody, 12);

        TextView overlayDesc = text(getString(R.string.overlay_desc), 12, TEXT_DIM, false);
        overlayDesc.setLineSpacing(dp(2), 1f);
        overlaySwitch = new Switch(this);
        overlaySwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        overlaySwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        overlaySwitch.setMinHeight(dp(48));
        overlaySwitch.setChecked(Prefs.showOverlayEnabled(this));
        overlaySwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setShowOverlay(this, on);
            Toast.makeText(this, on ? R.string.toast_overlay_on : R.string.toast_overlay_off, Toast.LENGTH_SHORT).show();
            updateUi();
        });
        overlaySwitch.setContentDescription(getString(R.string.overlay_title));
        privacyBody.addView(settingRow(getString(R.string.overlay_title), overlayDesc, overlaySwitch), topMargin(12));

        addDivider(privacyBody, 12);

        String keepTitle = getString(R.string.keep_screen_on_title);
        TextView keepDesc = text(getString(R.string.keep_screen_on_detail), 12, TEXT_DIM, false);
        keepDesc.setLineSpacing(dp(2), 1f);
        keepScreenSwitch = new Switch(this);
        keepScreenSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        keepScreenSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        keepScreenSwitch.setMinHeight(dp(48));
        keepScreenSwitch.setContentDescription(keepTitle);
        keepScreenSwitch.setChecked(Prefs.keepScreenOn(this));
        keepScreenSwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setKeepScreenOn(this, on);
            updateUi();
        });
        privacyBody.addView(settingRow(keepTitle, keepDesc, keepScreenSwitch), topMargin(12));
        container.addView(privacyAcc.card, topMargin(8));

        // 7) 自动化脚本
        SettingAccordion scriptsAcc = addAccordion(SEC_SCRIPTS, getString(R.string.settings_scripts_title));
        scriptsBadge = scriptsAcc.badge;
        buildScriptsBody(scriptsAcc.body);
        container.addView(scriptsAcc.card, topMargin(10));

        // 分区四：关于与更新
        container.addView(settingsGroupHeader(getString(R.string.settings_group_about)), topMargin(18));

        SettingAccordion aboutAcc = addAccordion(SEC_ABOUT, getString(R.string.settings_about_title));
        aboutBadge = aboutAcc.badge;
        aboutAcc.setSummary(getString(R.string.settings_about_summary, appVersionName(), ReleaseCheck.AUTHOR_NAME));
        aboutAcc.setBadge("v" + appVersionName(), TEXT_DIM);
        buildAboutBody(aboutAcc.body);
        container.addView(aboutAcc.card, topMargin(8));

        // 底部版本号脚注
        TextView footer = text(getString(R.string.settings_footer, appVersionName()),
                12, HINT, false);
        footer.setGravity(Gravity.CENTER_HORIZONTAL);
        container.addView(footer, topMargin(20));

        return container;
    }

    private View buildRestrictedHint() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(14), dp(12), dp(14), dp(14));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(AMBER_SURFACE);
        bg.setStroke(dp(1), AMBER_STROKE);
        box.setBackground(bg);

        box.addView(text(getString(R.string.setup_restricted_title), 14, AMBER_TEXT, true));
        TextView body = text(getString(R.string.setup_restricted_body),
                12, TEXT, false);
        body.setLineSpacing(dp(2), 1f);
        box.addView(body, topMargin(4));
        Button open = button(getString(R.string.setup_restricted_action), false);
        open.setOnClickListener(v -> open(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()), null));
        box.addView(open, topMargin(10, true));
        return box;
    }

    // ---- State Sync -------------------------------------------------------

    private void updateUi() {
        MainUi ui = MainUi.of(readUiInputs());
        if (ui.markSetupCompleted) {
            getSharedPreferences(Prefs.PREFS, MODE_PRIVATE).edit()
                    .putBoolean(Prefs.KEY_SETUP_COMPLETED, true).apply();
        }
        manualSetupStep = ui.manualSetupStep;
        render(ui);
        updateCallUi();
    }

    /** Reads everything one pass over the screen depends on. */
    private MainUi.Inputs readUiInputs() {
        MainUi.Inputs in = new MainUi.Inputs();
        // One snapshot for the whole pass, so the screen never mixes two states.
        in.st = BridgeState.get();
        in.tailnetOnly = Prefs.MODE_TAILNET.equals(Prefs.networkMode(this));
        in.paused = Prefs.isPaused(this);

        in.notifOk = notificationsAllowed();
        in.accessOk = PhoneAccessibilityService.instance != null;
        in.listenerOk = NotificationBridgeService.instance != null;
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        in.batteryOk = pm != null && pm.isIgnoringBatteryOptimizations(getPackageName());
        BridgeService.refreshPowerAndDataState(this);

        in.setupCompletedOnce = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE)
                .getBoolean(Prefs.KEY_SETUP_COMPLETED, false);
        in.activeTab = activeTab;
        in.manualSetupStep = manualSetupStep;
        in.checksExpanded = checksExpanded;
        in.sdk = Build.VERSION.SDK_INT;
        in.elapsedNow = SystemClock.elapsedRealtime();
        in.nowSeconds = System.currentTimeMillis() / 1000L;
        in.pairingCode = Prefs.getPairingCode(this);
        in.guardOn = Prefs.sensitiveGuardEnabled(this);
        in.overlayOn = Prefs.showOverlayEnabled(this);
        in.webhookConfigured = !Prefs.webhookUrl(this).isEmpty();
        in.webhookTesting = webhookTesting;
        in.strings = AndroidStrings.of(this);
        return in;
    }

    /** Draws what {@link MainUi} worked out. */
    private void render(MainUi ui) {
        setupContainer.setVisibility(ui.showFirstRunSetup ? View.VISIBLE : View.GONE);
        homeContainer.setVisibility(ui.activeTab == TAB_HOME && !ui.showFirstRunSetup ? View.VISIBLE : View.GONE);
        settingsContainer.setVisibility(ui.activeTab == TAB_SETTINGS ? View.VISIBLE : View.GONE);

        styleSegTab(tabHomeBtn, ui.activeTab == TAB_HOME);
        styleSegTab(tabSettingsBtn, ui.activeTab == TAB_SETTINGS);

        // ---- First-Run Setup
        Runnable tsRun = runner(ui.tsRun);
        setText(setupProgressText, getString(R.string.setup_progress, ui.done));
        setupRestrictedBox.setVisibility(
                ui.needRestricted && (ui.activeSetupIdx == 1 || ui.activeSetupIdx == 2) ? View.VISIBLE : View.GONE);

        bindStep(setupSteps[0], ui.notifOk ? DONE : TODO, ui.activeSetupIdx == 0,
                getString(R.string.setup_step_notifications_title),
                getString(R.string.setup_step_notifications_desc),
                getString(R.string.setup_step_notifications_action), true, this::requestNotifications, null, null);
        bindStep(setupSteps[1], ui.accessOk ? DONE : TODO, ui.activeSetupIdx == 1,
                getString(R.string.setup_step_accessibility_title),
                getString(R.string.setup_step_accessibility_desc),
                getString(R.string.setup_step_accessibility_action), true,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null), null, null);
        bindStep(setupSteps[2], ui.listenerOk ? DONE : TODO, ui.activeSetupIdx == 2,
                getString(R.string.setup_step_notification_access_title),
                getString(R.string.setup_step_notification_access_desc),
                getString(R.string.setup_step_notification_access_action), true,
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null), null, null);
        bindStep(setupSteps[3], ui.batteryOk ? DONE : TODO, ui.activeSetupIdx == 3,
                getString(R.string.setup_step_battery_title),
                getString(R.string.setup_step_battery_desc),
                getString(R.string.setup_step_battery_action), true, this::requestBatteryExemption, null, null);
        bindStep(setupSteps[4], ui.tsState, ui.activeSetupIdx == 4,
                ui.tsTitle, ui.tsDesc, ui.tsAction, ui.tsPrimary, tsRun, ui.tsSubDone, ui.tsSubProgress);
        tailnetSwitchHint.setVisibility(!ui.live && !ui.tailnetOnly ? View.VISIBLE : View.GONE);
        setupSkipLink.setVisibility(ui.canSkipSetup ? View.VISIBLE : View.GONE);

        // ---- Home Hero Banner
        styleBanner(surfaceOf(ui.bannerTone), strokeOf(ui.bannerTone));
        showStatusIndicator(ui.spinning, textOf(ui.indicatorTone));
        statusTitle.setTextColor(textOf(ui.titleTone));
        setText(statusTitle, ui.statusTitle);
        setText(statusDetail, ui.statusDetail);
        setText(statusActionBtn, ui.statusAction);
        styleButton(statusActionBtn, ui.statusPrimary);
        Runnable statusRun = runner(ui.statusRun);
        statusActionBtn.setOnClickListener(v -> statusRun.run());

        // Home warning banner when a permission drops, Tailscale key expiry is
        // close, or Android killed the app.
        if (ui.warningVisible) {
            warningBanner.setVisibility(View.VISIBLE);
            setText(warningText, ui.warningText);
            setText(warningActionBtn, ui.warningAction);
            Runnable warningRun = runner(ui.warningRun);
            warningActionBtn.setOnClickListener(v -> warningRun.run());
            renderMissingChecks(ui.missingChecks);
        } else {
            warningBanner.setVisibility(View.GONE);
            renderMissingChecks(null);
        }

        // Home Connect & Access cards (智能折叠：0 客户端自动展开，已配对默认收起)
        setText(codeText, ui.codeText);
        if (ui.pairingLockText != null) {
            setText(pairingLockText, ui.pairingLockText);
            pairingLockBox.setVisibility(View.VISIBLE);
        } else {
            pairingLockBox.setVisibility(View.GONE);
        }

        connectionNames.setVisibility(ui.connectionNames == null ? View.GONE : View.VISIBLE);
        if (ui.connectionNames != null) setText(connectionNames, ui.connectionNames);
        setText(urlText, ui.urlText);
        urlText.setTextColor(ui.hasUrl ? TEXT : TEXT_DIM);
        setEnabled(copyUrlLink, ui.hasUrl);
        setEnabled(shareUrlLink, ui.hasUrl);

        agentGuide.setVisibility(ui.setupPrompt != null || ui.firstPrompt != null ? View.VISIBLE : View.GONE);
        if (ui.agentHint != null) setText(agentHint, ui.agentHint);
        bindPrompt(setupPromptButton, ui.setupPrompt);
        bindPrompt(firstPromptButton, ui.firstPrompt);

        // 主页 2×2 仪表板：MCP 通道 & 保护与推送
        String modeLabel = getString(ui.tailnetOnly ? R.string.mode_tailnet_only : R.string.mode_public_funnel);
        if (tileMcp != null) {
            int dot;
            String badge;
            int badgeCol;
            String line2;
            boolean warn = false;
            if (ui.paused) {
                dot = GRAY;
                badge = getString(R.string.dash_badge_paused);
                badgeCol = TEXT_DIM;
                line2 = getString(R.string.dash_mcp_paused);
            } else if (!ui.live) {
                dot = ui.spinning ? BLUE : AMBER;
                badge = getString(ui.spinning ? R.string.dash_badge_connecting : R.string.dash_badge_attention);
                badgeCol = ui.spinning ? BLUE : AMBER_TEXT;
                line2 = ui.statusTitle;
                warn = !ui.spinning;
            } else if (ui.st.clientCount > 0) {
                dot = GREEN;
                badge = getString(R.string.dash_badge_online);
                badgeCol = GREEN_TEXT;
                line2 = getString(R.string.dash_mcp_clients, ui.st.clientCount);
            } else {
                dot = BLUE;
                badge = getString(R.string.dash_badge_waiting);
                badgeCol = BLUE;
                line2 = getString(R.string.dash_mcp_no_clients);
            }
            tileMcp.update(dot, badge, badgeCol, modeLabel, line2, warn);
        }
        if (tileProtect != null) {
            boolean allChecksOk = ui.done >= 5;
            boolean warn = !allChecksOk || !ui.guardOn;
            int dot = warn ? AMBER : GREEN;
            int badgeCol = allChecksOk ? GREEN_TEXT : AMBER_TEXT;
            String guardLine = getString(ui.guardOn ? R.string.dash_protect_guard_on : R.string.dash_protect_guard_off);
            boolean webhookOn = !Prefs.webhookUrl(this).isEmpty();
            String hookLine = getString(webhookOn ? R.string.dash_protect_hook_on : R.string.dash_protect_hook_off);
            tileProtect.update(dot, ui.done + "/5", badgeCol, guardLine, hookLine, warn);
        }

        if (homeClientStatusText != null) {
            String names = ui.st.clientNames == null ? "" : ui.st.clientNames.trim();
            if (ui.st.clientCount > 0 && !names.isEmpty()) {
                setText(homeClientStatusText, getString(R.string.home_runtime_connected, names));
                homeClientStatusText.setTextColor(TEXT);
            } else {
                setText(homeClientStatusText, getString(R.string.home_runtime_no_client));
                homeClientStatusText.setTextColor(TEXT_DIM);
            }
        }
        if (homeClientHealthBadge != null) {
            String badgeTxt;
            int badgeBg;
            int badgeFg;
            if (ui.paused) {
                badgeTxt = getString(R.string.home_runtime_status_paused);
                badgeBg = SURFACE;
                badgeFg = TEXT_DIM;
            } else if (ui.live && ui.done >= 5) {
                badgeTxt = getString(R.string.home_runtime_status_ok);
                badgeBg = GREEN_SURFACE;
                badgeFg = GREEN_TEXT;
            } else if (ui.spinning) {
                badgeTxt = getString(R.string.home_runtime_status_connecting);
                badgeBg = 0xFF172638;
                badgeFg = BLUE;
            } else {
                badgeTxt = getString(R.string.home_runtime_status_issue);
                badgeBg = AMBER_SURFACE;
                badgeFg = AMBER_TEXT;
            }
            setText(homeClientHealthBadge, badgeTxt);
            homeClientHealthBadge.setTextColor(badgeFg);
            GradientDrawable bbg = new GradientDrawable();
            bbg.setCornerRadius(dp(999));
            bbg.setColor(badgeBg);
            homeClientHealthBadge.setBackground(bbg);
        }
        setText(clientsText, ui.clientsText);
        setEnabled(revokeButton, ui.canRevoke);
        renderClientsList(ui.clientList);
        setText(activityText, ActivityLog.formatSummary(this, ui.st,
                ui.st.activityLastAt > 0L ? formatTimeShort(ui.st.activityLastAt) : ""));
        if (guardSwitch.isChecked() != ui.guardOn) {
            guardSwitch.setChecked(ui.guardOn);
        }
        if (overlaySwitch.isChecked() != ui.overlayOn) {
            overlaySwitch.setChecked(ui.overlayOn);
        }
        boolean keepOn = Prefs.keepScreenOn(this);
        if (keepScreenSwitch != null && keepScreenSwitch.isChecked() != keepOn) {
            keepScreenSwitch.setChecked(keepOn);
        }

        // ---- Settings views & accordion summaries
        styleModeSegment(modeFunnelSeg, !ui.tailnetOnly);
        styleModeSegment(modeTailnetSeg, ui.tailnetOnly);

        SettingAccordion netAcc = accordions.get(SEC_NETWORK);
        if (netAcc != null) {
            String host = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE)
                    .getString(Prefs.KEY_HOSTNAME, Prefs.DEFAULT_HOSTNAME);
            netAcc.setSummary(getString(R.string.settings_network_summary, modeLabel, host));
            if (ui.paused) {
                netAcc.setBadge(getString(R.string.dash_badge_paused), TEXT_DIM);
            } else if (ui.live) {
                netAcc.setBadge(getString(R.string.dash_badge_online), GREEN_TEXT);
            } else {
                netAcc.setBadge(getString(ui.spinning ? R.string.dash_badge_connecting : R.string.dash_badge_attention),
                        ui.spinning ? BLUE : AMBER_TEXT);
            }
        }

        SettingAccordion pairAcc = accordions.get(SEC_PAIRING);
        if (pairAcc != null) {
            if (ui.st.clientCount > 0) {
                pairAcc.setSummary(getString(R.string.settings_pairing_summary_connected, ui.st.clientCount, ui.codeText));
                pairAcc.setBadge(getString(R.string.settings_pairing_badge_connected, ui.st.clientCount), GREEN_TEXT);
            } else {
                pairAcc.setSummary(getString(R.string.settings_pairing_summary_empty, ui.codeText));
                pairAcc.setBadge(getString(R.string.settings_pairing_badge_empty), BLUE);
            }
        }

        SettingAccordion checksAcc = accordions.get(SEC_CHECKS);
        if (checksAcc != null) {
            checksAcc.setSummary(ui.checksSummary);
            checksAcc.setBadge(ui.done + "/5", textOf(ui.checksTone));
        }

        setText(webhookBadge, ui.webhookBadge);
        webhookBadge.setTextColor(textOf(ui.webhookBadgeTone));
        setText(webhookStatus, ui.webhookLine);
        webhookStatus.setTextColor(textOf(ui.webhookLineTone));
        setEnabled(webhookTestButton, ui.webhookTestEnabled);
        SettingAccordion hookAcc = accordions.get(SEC_WEBHOOK);
        if (hookAcc != null) {
            hookAcc.setSummary(ui.webhookLine);
        }

        SettingAccordion privacyAcc = accordions.get(SEC_PRIVACY);
        if (privacyAcc != null) {
            String onStr = getString(R.string.settings_state_on);
            String offStr = getString(R.string.settings_state_off);
            privacyAcc.setSummary(getString(R.string.settings_privacy_summary,
                    ui.guardOn ? onStr : offStr,
                    ui.overlayOn ? onStr : offStr,
                    keepOn ? onStr : offStr));
            privacyAcc.setBadge(ui.guardOn ? getString(R.string.dash_protect_guard_on) : getString(R.string.dash_protect_guard_off),
                    ui.guardOn ? GREEN_TEXT : AMBER_TEXT);
        }

        // 手风琴展开状态同步（若没有显式打开项且系统检查异常且此前用户手动展开了 checks，保持一致）
        for (Map.Entry<String, SettingAccordion> e : accordions.entrySet()) {
            boolean expanded = e.getKey().equals(openSettingSection);
            e.getValue().setExpanded(expanded);
        }
        settingsRestrictedBox.setVisibility(ui.needRestricted ? View.VISIBLE : View.GONE);
        updateShellUi();
        updateLocalAgentUi();
        updateSkillMemoryUi();
        if (SEC_SKILL_MEMORY.equals(openSettingSection) && skillMemoryRefresher != null) {
            skillMemoryRefresher.run();
        }

        bindStep(settingsSteps[0], ui.notifOk ? DONE : TODO, !ui.notifOk,
                getString(R.string.setup_step_notifications_title),
                getString(R.string.checks_notifications_desc),
                getString(R.string.action_allow), false, this::requestNotifications, null, null);
        bindStep(settingsSteps[1], ui.accessOk ? DONE : TODO, !ui.accessOk,
                getString(R.string.setup_step_accessibility_title),
                getString(R.string.checks_accessibility_desc),
                getString(R.string.action_open_settings), false,
                () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null), null, null);
        bindStep(settingsSteps[2], ui.listenerOk ? DONE : TODO, !ui.listenerOk,
                getString(R.string.setup_step_notification_access_title),
                getString(R.string.checks_notification_access_desc),
                getString(R.string.action_open_settings), false,
                () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null), null, null);
        bindStep(settingsSteps[3], ui.batteryOk ? DONE : TODO, !ui.batteryOk,
                getString(R.string.setup_step_battery_title),
                getString(R.string.checks_battery_desc),
                getString(R.string.action_allow), false, this::requestBatteryExemption, null, null);
        bindStep(settingsSteps[4], ui.tsState, !ui.live,
                ui.tsTitle, ui.tsDesc, ui.tsAction, ui.tsPrimary, tsRun, ui.tsSubDone, ui.tsSubProgress);
        renderScripts(ui.st);
    }

    /** What a tap on a button {@link MainUi} described does. Null when there is nothing to tap. */
    private Runnable runner(MainUi.Action action) {
        if (action == null) return null;
        String url = action.url;
        switch (action.act) {
            case TOGGLE_PAUSE:
                return this::togglePause;
            case OPEN_TAILSCALE:
                return () -> openTailscale(url);
            case OPEN_WEB:
                return () -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), null);
            case OPEN_SETTINGS:
                return () -> openSettingsSection(SEC_NETWORK);
            case SHOW_CHECKS:
                return () -> openSettingsSection(SEC_CHECKS);
            case REQUEST_NOTIFICATIONS:
                return this::requestNotifications;
            case OPEN_ACCESSIBILITY:
                return () -> open(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS), null);
            case OPEN_NOTIFICATION_ACCESS:
                return () -> open(new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS), null);
            case REQUEST_BATTERY:
                return this::requestBatteryExemption;
            case DISMISS_KILL_NOTICE:
                return () -> {
                    BridgeService.dismissBackgroundKillNotice(this);
                    updateUi();
                };
            case RECONNECT_TS:
                return () -> {
                    BridgeService.reconnectTailscale(this);
                    updateUi();
                };
            default:
                throw new IllegalStateException("No handler for " + action.act);
        }
    }

    private static int textOf(MainUi.Tone tone) {
        switch (tone) {
            case GREEN:
                return GREEN_TEXT;
            case AMBER:
                return AMBER_TEXT;
            case DIM:
                return TEXT_DIM;
            default:
                return TEXT;
        }
    }

    private static int surfaceOf(MainUi.Tone tone) {
        switch (tone) {
            case GREEN:
                return GREEN_SURFACE;
            case AMBER:
                return AMBER_SURFACE;
            default:
                return SURFACE;
        }
    }

    private static int strokeOf(MainUi.Tone tone) {
        switch (tone) {
            case GREEN:
                return GREEN_STROKE;
            case AMBER:
                return AMBER_STROKE;
            default:
                return STROKE;
        }
    }

    private void bindStep(SetupStep step, int state, boolean expanded, String title,
                          String desc, String actionLabel, boolean primary, Runnable run,
                          String subDone, String subProgress) {
        step.setTitle(title);
        step.set(state, expanded, desc, actionLabel, primary, run, subDone, subProgress);
    }

    private boolean notificationsAllowed() {
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED;
        }
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        return nm == null || nm.areNotificationsEnabled();
    }

    private String appVersionName() {
        try {
            String v = getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
            return TextUtils.isEmpty(v) ? "0.7.13" : v;
        } catch (Exception e) {
            return "0.7.13";
        }
    }

    // ---- Actions ----------------------------------------------------------

    private void requestNotifications() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQ_NOTIFICATIONS);
        } else {
            openNotificationSettings();
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == 71) {
            CallManager.get(this).refreshReadiness(this::updateCallUi);
            return;
        }
        if (requestCode != REQ_NOTIFICATIONS || Build.VERSION.SDK_INT < 33) return;
        boolean granted = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        if (!granted && !shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            openNotificationSettings();
        }
        updateUi();
    }

    private void openNotificationSettings() {
        Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
        i.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
        open(i, new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri()));
    }

    private void requestBatteryExemption() {
        open(new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, packageUri()),
                new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
    }

    private void togglePause() {
        boolean pause = !Prefs.isPaused(this);
        BridgeService.setPaused(this, pause);
        updateUi();
        Toast.makeText(this, pause ? R.string.toast_paused : R.string.toast_resumed, Toast.LENGTH_SHORT).show();
    }

    private void renderMissingChecks(List<MainUi.MissingCheck> checks) {
        if (checks == null || checks.isEmpty()) {
            warningChecksList.setVisibility(View.GONE);
            if (!lastMissingChecksSignature.isEmpty()) {
                warningChecksList.removeAllViews();
                lastMissingChecksSignature = "";
            }
            return;
        }
        warningChecksList.setVisibility(View.VISIBLE);
        StringBuilder sig = new StringBuilder();
        for (MainUi.MissingCheck item : checks) {
            sig.append(item.id).append('|').append(item.label).append('|').append(item.actionLabel).append('\n');
        }
        String nextSig = sig.toString();
        if (nextSig.equals(lastMissingChecksSignature)) return;
        lastMissingChecksSignature = nextSig;

        warningChecksList.removeAllViews();
        for (int i = 0; i < checks.size(); i++) {
            View row = buildMissingCheckRow(checks.get(i));
            warningChecksList.addView(row, i == 0 ? new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT) : topMargin(6));
        }
    }

    private View buildMissingCheckRow(MainUi.MissingCheck item) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(44));
        row.setPadding(dp(12), dp(8), dp(12), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(9));
        bg.setColor(BG);
        bg.setStroke(dp(1), AMBER_STROKE);
        row.setBackground(bg);

        TextView labelView = text(item.label, 13, TEXT, true);
        row.addView(labelView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView actionView = text(item.actionLabel, 13, BLUE, true);
        LinearLayout.LayoutParams alp = wrap();
        alp.leftMargin = dp(10);
        row.addView(actionView, alp);

        Runnable run = runner(item.run);
        row.setOnClickListener(v -> {
            if (run != null) run.run();
        });
        return row;
    }

    private void confirmResetTailscale() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_reset_tailscale_title)
                .setMessage(R.string.dialog_reset_tailscale_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_reset, (dialog, which) -> {
                    boolean started = BridgeService.resetTailscaleNode(this);
                    updateUi();
                    Toast.makeText(this, started
                            ? R.string.toast_tailscale_resetting
                            : R.string.toast_tailscale_reset_failed, Toast.LENGTH_LONG).show();
                })
                .show();
    }

    private void renderClientsList(List<BridgeState.ConnectedClient> clients) {
        if (clients == null || clients.isEmpty()) {
            clientsListBox.setVisibility(View.GONE);
            if (!lastClientsSignature.isEmpty()) {
                clientsListBox.removeAllViews();
                lastClientsSignature = "";
            }
            return;
        }
        clientsListBox.setVisibility(View.VISIBLE);
        StringBuilder sig = new StringBuilder();
        for (BridgeState.ConnectedClient c : clients) {
            sig.append(c.clientId).append('|').append(c.clientName).append('|').append(c.createdAt)
                    .append('|').append(revokingClientIds.contains(c.clientId) ? '1' : '0').append('\n');
        }
        String nextSig = sig.toString();
        if (nextSig.equals(lastClientsSignature)) return;
        lastClientsSignature = nextSig;

        clientsListBox.removeAllViews();
        for (int i = 0; i < clients.size(); i++) {
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(STROKE);
                clientsListBox.addView(sep, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
            BridgeState.ConnectedClient c = clients.get(i);
            clientsListBox.addView(buildClientRow(c));
        }
    }

    private View buildClientRow(BridgeState.ConnectedClient c) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(12), dp(8), dp(10), dp(8));

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);

        TextView nameView = text(c.clientName, 14, TEXT, true);
        nameView.setSingleLine(true);
        nameView.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(nameView);

        String sub = formatClientMeta(c);
        TextView metaView = text(sub, 12, TEXT_DIM, false);
        metaView.setSingleLine(true);
        metaView.setEllipsize(TextUtils.TruncateAt.END);
        col.addView(metaView, topMargin(2));

        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        boolean revoking = revokingClientIds.contains(c.clientId);
        TextView revokeLink = inlineAction(getString(revoking ? R.string.action_revoking : R.string.action_revoke), RED, true);
        setEnabled(revokeLink, !revoking);
        revokeLink.setContentDescription(getString(R.string.action_revoke_client_desc, c.clientName));
        revokeLink.setOnClickListener(v -> confirmRevokeClient(c));
        LinearLayout.LayoutParams rlp = wrap();
        rlp.leftMargin = dp(8);
        row.addView(revokeLink, rlp);
        return row;
    }

    private String formatClientMeta(BridgeState.ConnectedClient c) {
        String id = shortClientId(c.clientId);
        if (c.createdAt <= 0L) return id;
        return getString(R.string.clients_paired_meta, formatDateTime(c.createdAt * 1000L), id);
    }

    private String formatDateTime(long unixMs) {
        Locale locale = getResources().getConfiguration().getLocales().get(0);
        String pattern = Locale.ENGLISH.getLanguage().equals(locale.getLanguage())
                ? "MMM d, HH:mm"
                : android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMdHm");
        return new SimpleDateFormat(pattern, locale).format(new Date(unixMs));
    }

    private String formatTimeShort(long unixMs) {
        Calendar now = Calendar.getInstance();
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(unixMs);
        boolean sameDay = now.get(Calendar.YEAR) == cal.get(Calendar.YEAR)
                && now.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR);
        return new SimpleDateFormat(sameDay ? "HH:mm" : "MM-dd HH:mm", Locale.getDefault())
                .format(new Date(unixMs));
    }

    private static String shortClientId(String id) {
        if (id == null) return "";
        return id.length() > 14 ? id.substring(0, 14) + "…" : id;
    }

    private void confirmRevokeClient(BridgeState.ConnectedClient c) {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dialog_revoke_client_title, c.clientName))
                .setMessage(R.string.dialog_revoke_client_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_revoke, (dialog, which) -> revokeClient(c))
                .show();
    }

    private void revokeClient(BridgeState.ConnectedClient c) {
        if (!revokingClientIds.add(c.clientId)) return;
        updateUi();
        new Thread(() -> {
            String message;
            try {
                boolean revoked = ControlClient.revokeClient(c.clientId);
                me.hyunseob.droidpod.skills.SkillStore.get(this).revokeClient(c.clientId);
                message = getString(revoked ? R.string.toast_client_revoked : R.string.toast_client_already_revoked,
                        c.clientName);
            } catch (Exception e) {
                message = getString(R.string.toast_revoke_unreachable);
            }
            final String toast = message;
            runOnUiThread(() -> {
                revokingClientIds.remove(c.clientId);
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-revoke-one").start();
    }

    // ---- Recent activity ----------------------------------------------------

    /** Opens the activity log. It is read from tsfunnel each time, never kept in the app. */
    private void showActivity() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        // Keeps the list out of what remote clients read; see isActivityLogNode.
        box.setId(R.id.activity_log);
        TextView note = text(getString(R.string.activity_note), 12, TEXT_DIM, false);
        note.setLineSpacing(dp(2), 1f);
        note.setPadding(dp(24), dp(8), dp(24), dp(10));
        box.addView(note);
        TextView message = text(getString(R.string.activity_loading), 14, TEXT, false);
        message.setPadding(dp(24), dp(10), dp(24), dp(16));
        box.addView(message);
        ListView list = new ListView(this);
        list.setDivider(new ColorDrawable(STROKE));
        list.setDividerHeight(dp(1));
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setVisibility(View.GONE);
        box.addView(list);

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.activity_title)
                .setView(box)
                .setPositiveButton(R.string.action_close, null)
                .setNegativeButton(R.string.action_clear, (d, w) -> confirmClearActivity())
                .create();
        if (Build.VERSION.SDK_INT >= 30 && Build.VERSION.SDK_INT < 33) secure(dialog.getWindow());
        dialog.show();
        activityDialog = dialog;
        Button clear = dialog.getButton(AlertDialog.BUTTON_NEGATIVE);
        clear.setEnabled(false);
        new Thread(() -> {
            List<ActivityLog.Entry> entries = null;
            try {
                entries = ControlClient.activity();
            } catch (Exception e) {
                // Told apart from an empty log below.
            }
            final List<ActivityLog.Entry> loaded = entries;
            runOnUiThread(() -> {
                if (!dialog.isShowing()) return;
                if (loaded == null || loaded.isEmpty()) {
                    message.setText(loaded == null ? R.string.toast_script_unreachable : R.string.activity_empty);
                    return;
                }
                message.setVisibility(View.GONE);
                list.setAdapter(new ActivityAdapter(loaded));
                list.setVisibility(View.VISIBLE);
                clear.setEnabled(true);
            });
        }, "droidpod-activity").start();
    }

    private final class ActivityAdapter extends ArrayAdapter<ActivityLog.Entry> {
        ActivityAdapter(List<ActivityLog.Entry> entries) {
            super(MainActivity.this, 0, entries);
        }

        @Override
        public boolean areAllItemsEnabled() {
            return false;
        }

        @Override
        public boolean isEnabled(int position) {
            return false;
        }

        @Override
        public View getView(int position, View reuse, ViewGroup parent) {
            LinearLayout row = (LinearLayout) reuse;
            if (row == null) {
                row = new LinearLayout(MainActivity.this);
                row.setOrientation(LinearLayout.VERTICAL);
                row.setPadding(dp(24), dp(10), dp(24), dp(10));
                row.addView(text("", 14, TEXT, true));
                TextView meta = text("", 12, TEXT_DIM, false);
                meta.setLineSpacing(dp(2), 1f);
                row.addView(meta, topMargin(2));
            }
            ActivityLog.Entry e = getItem(position);
            ((TextView) row.getChildAt(0)).setText(ActivityLog.title(MainActivity.this, e));
            TextView meta = (TextView) row.getChildAt(1);
            meta.setText(ActivityLog.meta(MainActivity.this, e, formatDateTime(e.lastAt)));
            meta.setTextColor(e.isProblem() ? AMBER_TEXT : TEXT_DIM);
            return row;
        }
    }

    private void confirmClearActivity() {
        activityDialog = new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_clear_activity_title)
                .setMessage(R.string.dialog_clear_activity_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_clear, (dialog, which) -> clearActivity())
                .show();
    }

    private void clearActivity() {
        new Thread(() -> {
            int message;
            try {
                ControlClient.clearActivity();
                message = R.string.toast_activity_cleared;
            } catch (Exception e) {
                message = R.string.toast_activity_clear_failed;
            }
            final int toast = message;
            runOnUiThread(() -> {
                Toast.makeText(getApplicationContext(), toast, Toast.LENGTH_LONG).show();
                if (!isDestroyed()) updateUi();
            });
        }, "droidpod-activity-clear").start();
    }

    // ---- AI phone calls ----------------------------------------------------

    private void buildCallSettingsBody(LinearLayout card) {
        CallSettings call = new CallSettings(this);

        TextView callDesc = text(getString(R.string.settings_call_desc), 12, TEXT_DIM, false);
        callDesc.setLineSpacing(dp(2), 1f);
        card.addView(callDesc, topMargin(2));

        // 1) 2×2 绿色状态指示卡（与主页同风格，点击未就绪卡片可直达修复）
        callTilePerms = new CallStatusTile(getString(R.string.call_tile_perms), this::requestCallPermissions);
        callTileCompanion = new CallStatusTile(getString(R.string.call_tile_companion),
                () -> CallManager.get(this).refreshReadiness(this::updateCallUi));
        callTileAudio = new CallStatusTile(getString(R.string.call_tile_audio),
                () -> CallManager.get(this).refreshReadiness(this::updateCallUi));
        callTileCreds = new CallStatusTile(getString(R.string.call_tile_creds), () -> {
            callCredsExpanded = true;
            if (callCredsBody != null) callCredsBody.setVisibility(View.VISIBLE);
            if (callCredsArrow != null) setText(callCredsArrow, "▾");
        });
        card.addView(tileRow(callTilePerms.box, callTileCompanion.box), topMargin(10));
        card.addView(tileRow(callTileAudio.box, callTileCreds.box), topMargin(8));

        // 实时运行状态条 + 快捷刷新/测试按钮
        LinearLayout liveBar = new LinearLayout(this);
        liveBar.setOrientation(LinearLayout.VERTICAL);
        liveBar.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable liveBg = new GradientDrawable();
        liveBg.setColor(BG);
        liveBg.setStroke(dp(1), STROKE);
        liveBg.setCornerRadius(dp(10));
        liveBar.setBackground(liveBg);

        callLiveStatusText = text("", 12, TEXT_DIM, false);
        callLiveStatusText.setLineSpacing(dp(2), 1f);
        liveBar.addView(callLiveStatusText);

        LinearLayout liveActions = new LinearLayout(this);
        liveActions.setOrientation(LinearLayout.HORIZONTAL);
        callTestVolcButton = button(getString(R.string.settings_call_test_volc), false);
        callTestVolcButton.setTextSize(12);
        callTestVolcButton.setMinHeight(dp(36));
        callTestVolcButton.setMinimumHeight(dp(36));
        Button refreshCallBtn = button(getString(R.string.settings_call_refresh_status), false);
        refreshCallBtn.setTextSize(12);
        refreshCallBtn.setMinHeight(dp(36));
        refreshCallBtn.setMinimumHeight(dp(36));
        refreshCallBtn.setOnClickListener(v -> CallManager.get(this).refreshReadiness(this::updateCallUi));
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        testLp.rightMargin = dp(8);
        liveActions.addView(callTestVolcButton, testLp);
        liveActions.addView(refreshCallBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        liveBar.addView(liveActions, topMargin(8));

        callCredTestText = text("", 12, TEXT_DIM, false);
        callCredTestText.setLineSpacing(dp(2), 1f);
        callCredTestText.setVisibility(View.GONE);
        liveBar.addView(callCredTestText, topMargin(6));
        card.addView(liveBar, topMargin(10));

        // 2) 基础代接策略
        Switch callEnabled = styledSwitch(call.enabled());
        card.addView(settingRow(getString(R.string.settings_call_enabled),
                text(getString(R.string.settings_call_enabled_desc), 12, TEXT_DIM, false), callEnabled), topMargin(10));

        Spinner mode = new Spinner(this);
        String[] modes = {
            getString(R.string.call_mode_all),
            getString(R.string.call_mode_selected),
            getString(R.string.call_mode_timeout),
            getString(R.string.call_mode_off),
        };
        mode.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, modes));
        AnswerMode am = call.answerMode();
        mode.setSelection(am == AnswerMode.ALL ? 0 : am == AnswerMode.SELECTED_CONTACTS ? 1
                : am == AnswerMode.TIMEOUT ? 2 : 3);
        card.addView(text(getString(R.string.settings_call_answer_mode), 13, TEXT_DIM, true), topMargin(12));
        card.addView(mode, fieldParams());

        Spinner audioMode = new Spinner(this);
        String[] audioModes = {
            getString(R.string.call_audio_mode_auto),
            getString(R.string.call_audio_mode_direct),
            getString(R.string.call_audio_mode_redirect),
        };
        audioMode.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, audioModes));
        int curAudio = call.audioModeWire();
        audioMode.setSelection(curAudio == me.hyunseob.droidpod.shell.ShellCallAudio.DIRECT ? 1
                : curAudio == me.hyunseob.droidpod.shell.ShellCallAudio.REDIRECT ? 2 : 0);
        card.addView(text(getString(R.string.settings_call_audio_mode), 13, TEXT_DIM, true), topMargin(12));
        card.addView(audioMode, fieldParams());

        Spinner defaultSim = new Spinner(this);
        defaultSim.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, simSlotLabels(false)));
        defaultSim.setSelection(call.defaultSimSlot());
        card.addView(text(getString(R.string.settings_call_default_sim_label), 13, TEXT_DIM, true), topMargin(12));
        card.addView(defaultSim, fieldParams());

        EditText ringSec = field(String.valueOf(call.ringTimeoutSeconds()),
                getString(R.string.settings_call_ring_timeout_hint), InputType.TYPE_CLASS_NUMBER);
        card.addView(text(getString(R.string.settings_call_ring_timeout_label), 13, TEXT_DIM, true), topMargin(12));
        card.addView(ringSec, fieldParams());

        EditText allow = field(TextUtils.join(",", call.selectedNumbers()),
                getString(R.string.settings_call_selected_hint), InputType.TYPE_CLASS_TEXT);
        card.addView(text(getString(R.string.settings_call_selected_label), 13, TEXT_DIM, true), topMargin(12));
        card.addView(allow, fieldParams());
        Button pick = button(getString(R.string.settings_call_pick_contacts), false);
        pick.setOnClickListener(v -> pickCallContacts(allow));
        card.addView(pick, topMargin(8));

        // 3) 分场景来电回复规则面板（普通来电 + 外卖 + 快递 + 营销推销）
        LinearLayout rulesBox = subPanel();
        rulesBox.addView(text(getString(R.string.call_rules_title), 14, TEXT, true));
        TextView rulesDesc = text(getString(R.string.call_rules_desc), 12, TEXT_DIM, false);
        rulesDesc.setLineSpacing(dp(2), 1f);
        rulesBox.addView(rulesDesc, topMargin(3));

        EditText normalReply = field(call.normalReply(), getString(R.string.call_rule_normal_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        rulesBox.addView(text(getString(R.string.call_rule_normal_label), 13, TEXT, true), topMargin(12));
        rulesBox.addView(normalReply, fieldParams());

        addDivider(rulesBox, 12);
        Switch deliverySwitch = styledSwitch(call.deliveryEnabled());
        rulesBox.addView(settingRow(getString(R.string.call_rule_delivery_label),
                text(getString(R.string.call_rule_delivery_desc), 11, TEXT_DIM, false), deliverySwitch), topMargin(10));
        EditText deliveryReply = field(call.deliveryReply(), getString(R.string.call_rule_delivery_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        rulesBox.addView(deliveryReply, fieldParams());

        addDivider(rulesBox, 12);
        Switch courierSwitch = styledSwitch(call.courierEnabled());
        rulesBox.addView(settingRow(getString(R.string.call_rule_courier_label),
                text(getString(R.string.call_rule_courier_desc), 11, TEXT_DIM, false), courierSwitch), topMargin(10));
        EditText courierReply = field(call.courierReply(), getString(R.string.call_rule_courier_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        rulesBox.addView(courierReply, fieldParams());

        addDivider(rulesBox, 12);
        Switch spamSwitch = styledSwitch(call.spamEnabled());
        rulesBox.addView(settingRow(getString(R.string.call_rule_spam_label),
                text(getString(R.string.call_rule_spam_desc), 11, TEXT_DIM, false), spamSwitch), topMargin(10));
        EditText spamReply = field(call.spamReply(), getString(R.string.call_rule_spam_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        rulesBox.addView(spamReply, fieldParams());

        card.addView(rulesBox, topMargin(14));

        // 4) 二级折叠：低频的火山凭据、开场白与补充人设
        LinearLayout credsBox = subPanel();
        LinearLayout credsHeader = new LinearLayout(this);
        credsHeader.setOrientation(LinearLayout.HORIZONTAL);
        credsHeader.setGravity(Gravity.CENTER_VERTICAL);
        credsHeader.setMinimumHeight(dp(36));
        credsHeader.addView(text(getString(R.string.settings_call_advanced_toggle), 13, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        callCredsArrow = text(callCredsExpanded ? "▾" : "▸", 13, BLUE, true);
        credsHeader.addView(callCredsArrow, wrap());
        credsHeader.setOnClickListener(v -> {
            callCredsExpanded = !callCredsExpanded;
            if (callCredsBody != null) {
                callCredsBody.setVisibility(callCredsExpanded ? View.VISIBLE : View.GONE);
            }
            if (callCredsArrow != null) {
                setText(callCredsArrow, callCredsExpanded ? "▾" : "▸");
            }
        });
        credsBox.addView(credsHeader);

        callCredsBody = new LinearLayout(this);
        callCredsBody.setOrientation(LinearLayout.VERTICAL);
        callCredsBody.setVisibility(callCredsExpanded ? View.VISIBLE : View.GONE);

        EditText greet = field(call.greeting(), getString(R.string.settings_call_greeting_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        callCredsBody.addView(text(getString(R.string.settings_call_greeting_label), 13, TEXT_DIM, true), topMargin(10));
        callCredsBody.addView(greet, fieldParams());

        EditText persona = field(call.persona(), getString(R.string.settings_call_persona_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        callCredsBody.addView(text(getString(R.string.settings_call_persona_label), 13, TEXT_DIM, true), topMargin(12));
        callCredsBody.addView(persona, fieldParams());

        EditText apiKey = field("", getString(R.string.settings_call_api_key_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        callCredsBody.addView(text(getString(R.string.settings_call_api_key_label), 13, TEXT_DIM, true), topMargin(12));
        callCredsBody.addView(apiKey, fieldParams());
        EditText appId = field("", getString(R.string.settings_call_app_id_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        callCredsBody.addView(text(getString(R.string.settings_call_app_id_label), 13, TEXT_DIM, true), topMargin(12));
        callCredsBody.addView(appId, fieldParams());
        EditText accessKey = field("", getString(R.string.settings_call_access_key_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        callCredsBody.addView(text(getString(R.string.settings_call_access_key_label), 13, TEXT_DIM, true), topMargin(12));
        callCredsBody.addView(accessKey, fieldParams());

        credsBox.addView(callCredsBody);
        card.addView(credsBox, topMargin(14));

        Button saveCall = button(getString(R.string.action_save), true);
        saveCall.setOnClickListener(v -> {
            call.setEnabled(callEnabled.isChecked());
            int idx = mode.getSelectedItemPosition();
            call.setAnswerMode(idx == 0 ? AnswerMode.ALL : idx == 1 ? AnswerMode.SELECTED_CONTACTS
                    : idx == 2 ? AnswerMode.TIMEOUT : AnswerMode.OFF);
            int aIdx = audioMode.getSelectedItemPosition();
            call.setAudioModeWire(aIdx == 1 ? me.hyunseob.droidpod.shell.ShellCallAudio.DIRECT
                    : aIdx == 2 ? me.hyunseob.droidpod.shell.ShellCallAudio.REDIRECT
                    : me.hyunseob.droidpod.shell.ShellCallAudio.AUTO);
            call.setDefaultSimSlot(defaultSim.getSelectedItemPosition());
            try {
                call.setRingTimeoutSeconds(Integer.parseInt(ringSec.getText().toString().trim()));
            } catch (NumberFormatException e) {
                call.setRingTimeoutSeconds(CallPolicy.DEFAULT_RING_TIMEOUT_SECONDS);
            }
            java.util.HashSet<String> nums = new java.util.HashSet<>();
            for (String part : allow.getText().toString().split("[,;\\s]+")) {
                if (!part.trim().isEmpty()) nums.add(part.trim());
            }
            call.setSelectedNumbers(nums);
            call.setNormalReply(normalReply.getText().toString().trim());
            call.setDeliveryEnabled(deliverySwitch.isChecked());
            call.setDeliveryReply(deliveryReply.getText().toString().trim());
            call.setCourierEnabled(courierSwitch.isChecked());
            call.setCourierReply(courierReply.getText().toString().trim());
            call.setSpamEnabled(spamSwitch.isChecked());
            call.setSpamReply(spamReply.getText().toString().trim());
            call.setGreeting(greet.getText().toString().trim());
            call.setPersona(persona.getText().toString().trim());
            requestCallPermissions();
            String key = apiKey.getText().toString().trim();
            String id = appId.getText().toString().trim();
            String access = accessKey.getText().toString().trim();
            if (!key.isEmpty() || (!id.isEmpty() && !access.isEmpty())) {
                try {
                    new CallCredentialStore(this).save(key, id, access);
                } catch (Exception ex) {
                    Toast.makeText(this, R.string.settings_call_save_failed, Toast.LENGTH_SHORT).show();
                    return;
                }
            }
            Toast.makeText(this, R.string.toast_call_saved, Toast.LENGTH_SHORT).show();
            updateCallUi();
            CallManager.get(this).refreshReadiness(this::updateCallUi);
        });
        card.addView(saveCall, topMargin(14));

        // 5) 电话任务管理区（与主页同步：专项来电接听任务 + 预约外呼任务）
        LinearLayout tasksPanel = subPanel();
        LinearLayout tpHead = new LinearLayout(this);
        tpHead.setOrientation(LinearLayout.HORIZONTAL);
        tpHead.setGravity(Gravity.CENTER_VERTICAL);
        tpHead.addView(text(getString(R.string.call_tasks_panel_title), 14, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button addInBtn = button(getString(R.string.call_task_add_incoming_short), false);
        addInBtn.setTextSize(11);
        addInBtn.setMinHeight(dp(32));
        addInBtn.setMinimumHeight(dp(32));
        addInBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        addInBtn.setOnClickListener(v -> showIncomingTaskDialog(null));
        Button addOutBtn = button(getString(R.string.call_task_add_dial_short), false);
        addOutBtn.setTextSize(11);
        addOutBtn.setMinHeight(dp(32));
        addOutBtn.setMinimumHeight(dp(32));
        addOutBtn.setPadding(dp(10), dp(4), dp(10), dp(4));
        addOutBtn.setOnClickListener(v -> showScheduledDialDialog(null));
        LinearLayout.LayoutParams bGap = wrap();
        bGap.leftMargin = dp(6);
        tpHead.addView(addInBtn, wrap());
        tpHead.addView(addOutBtn, bGap);
        tasksPanel.addView(tpHead);

        settingsTasksListBox = new LinearLayout(this);
        settingsTasksListBox.setOrientation(LinearLayout.VERTICAL);
        tasksPanel.addView(settingsTasksListBox, topMargin(10));
        card.addView(tasksPanel, topMargin(14));

        callTestVolcButton.setOnClickListener(v -> {
            callTestVolcButton.setEnabled(false);
            callCredTestText.setVisibility(View.VISIBLE);
            callCredTestText.setTextColor(TEXT_DIM);
            callCredTestText.setText(getString(R.string.call_test_testing));
            CallManager.get(this).testVolcCredentials(
                    apiKey.getText().toString().trim(),
                    appId.getText().toString().trim(),
                    accessKey.getText().toString().trim(),
                    (ok, kind, code, elapsedMs) -> {
                        if (callTestVolcButton != null) callTestVolcButton.setEnabled(true);
                        if (callCredTestText == null) return;
                        callCredTestText.setVisibility(View.VISIBLE);
                        if (ok) {
                            callCredTestText.setTextColor(GREEN_TEXT);
                            callCredTestText.setText(getString(R.string.call_test_ok, elapsedMs));
                        } else if ("not_configured".equals(kind)) {
                            callCredTestText.setTextColor(AMBER_TEXT);
                            callCredTestText.setText(getString(R.string.call_test_not_configured));
                        } else if ("auth".equals(kind)) {
                            callCredTestText.setTextColor(RED);
                            callCredTestText.setText(getString(R.string.call_test_auth_failed,
                                    code != null ? String.valueOf(code) : "401/403"));
                        } else if ("rate_limited".equals(kind)) {
                            callCredTestText.setTextColor(AMBER_TEXT);
                            callCredTestText.setText(getString(R.string.call_test_rate_limited));
                        } else if ("timeout".equals(kind)) {
                            callCredTestText.setTextColor(RED);
                            callCredTestText.setText(getString(R.string.call_test_timeout));
                        } else if ("load_failed".equals(kind)) {
                            callCredTestText.setTextColor(RED);
                            callCredTestText.setText(getString(R.string.call_test_load_failed));
                        } else if ("provider".equals(kind)) {
                            callCredTestText.setTextColor(RED);
                            callCredTestText.setText(getString(R.string.call_test_provider,
                                    code != null ? String.valueOf(code) : "unknown"));
                        } else {
                            callCredTestText.setTextColor(RED);
                            callCredTestText.setText(getString(R.string.call_test_network));
                        }
                    });
        });

        updateCallUi();
    }

    private void updateCallUi() {
        if (callBadge == null) return;
        CallManager.UiSnapshot s = CallManager.get(this).uiSnapshot();
        boolean ready = s.enabled && s.phonePermissions && s.companionReady
                && s.audioVerified && s.credentialsConfigured;
        String badgeText;
        int badgeColor;
        int dotColor;
        boolean warn = false;
        if (s.aiActive) {
            badgeText = getString(R.string.call_badge_active);
            badgeColor = GREEN_TEXT;
            dotColor = GREEN;
        } else if (!s.enabled) {
            badgeText = getString(R.string.call_badge_off);
            badgeColor = TEXT_DIM;
            dotColor = GRAY;
        } else if (ready) {
            badgeText = getString(R.string.call_badge_ready);
            badgeColor = GREEN_TEXT;
            dotColor = GREEN;
        } else {
            badgeText = getString(R.string.call_badge_not_ready);
            badgeColor = AMBER_TEXT;
            dotColor = AMBER;
            warn = true;
        }
        setText(callBadge, badgeText);
        callBadge.setTextColor(badgeColor);

        // 更新 AI 电话展开区的 2×2 绿色状态小卡片
        if (callTilePerms != null) {
            callTilePerms.update(s.phonePermissions,
                    getString(s.phonePermissions ? R.string.call_tile_ok : R.string.call_tile_missing));
        }
        if (callTileCompanion != null) {
            callTileCompanion.update(s.companionReady,
                    getString(s.companionReady ? R.string.call_tile_ready : R.string.call_tile_not_ready));
        }
        if (callTileAudio != null) {
            callTileAudio.update(s.audioVerified,
                    getString(s.audioVerified ? R.string.call_tile_verified : R.string.call_tile_unverified));
        }
        if (callTileCreds != null) {
            callTileCreds.update(s.credentialsConfigured,
                    getString(s.credentialsConfigured ? R.string.call_status_saved : R.string.call_status_not_saved));
        }

        String live;
        if (s.aiActive) {
            live = getString(R.string.call_status_live_active,
                    s.activeCaller.isEmpty() ? s.activePhase : s.activeCaller);
        } else if (!s.activePhase.isEmpty()) {
            live = getString(R.string.call_status_live_ringing,
                    s.activeCaller.isEmpty() ? s.activePhase : s.activeCaller);
        } else if (s.enabled) {
            live = getString(R.string.call_status_live_idle);
        } else {
            live = getString(R.string.call_status_live_off);
        }
        if (callLiveStatusText != null) {
            String liveLine = getString(R.string.call_live_line, live);
            if (!s.detail.isEmpty()) {
                liveLine = liveLine + " · " + s.detail;
            }
            setText(callLiveStatusText, liveLine);
            callLiveStatusText.setTextColor(s.aiActive ? GREEN_TEXT : (!s.detail.isEmpty() ? AMBER_TEXT : TEXT_DIM));
        }

        String modeText;
        if (!s.enabled) {
            modeText = getString(R.string.call_status_live_off);
        } else if (s.answerMode == AnswerMode.ALL) {
            modeText = getString(R.string.dash_call_mode_all);
        } else if (s.answerMode == AnswerMode.SELECTED_CONTACTS) {
            modeText = getString(R.string.dash_call_mode_selected);
        } else if (s.answerMode == AnswerMode.TIMEOUT) {
            modeText = getString(R.string.dash_call_mode_timeout, s.ringTimeoutSec);
        } else {
            modeText = getString(R.string.call_status_live_off);
        }
        String subLine;
        if (s.lastCallEndedAt > 0L) {
            String hhmm = new SimpleDateFormat("HH:mm", Locale.getDefault()).format(new Date(s.lastCallEndedAt));
            subLine = getString(R.string.dash_call_last, hhmm, s.lastCallDurationSec);
        } else if (!s.enabled) {
            subLine = getString(R.string.dash_call_tap_setup);
        } else if (ready) {
            subLine = getString(R.string.dash_call_audio_ok);
        } else {
            subLine = getString(R.string.dash_call_need_fix);
        }

        if (tileCall != null) {
            tileCall.update(dotColor, badgeText, badgeColor, modeText, subLine, warn);
        }
        SettingAccordion callAcc = accordions.get(SEC_CALL);
        if (callAcc != null) {
            callAcc.setSummary(modeText + " · " + subLine);
        }

        refreshCallTasksUi(false);
        refreshRecentCallsUi(false);
    }

    /** 刷新主页与设置页的「来电接听任务 + 预约外呼任务」列表（按签名节流避免每秒重建）。 */
    private void refreshCallTasksUi(boolean force) {
        if (homeTasksListBox == null && settingsTasksListBox == null) return;
        CallManager cm = CallManager.get(this);
        List<CallPolicy.IncomingTaskRule> incoming = cm.listIncomingTasks();
        List<ScheduledDialStore.Task> dials = cm.listScheduledDials();

        StringBuilder sig = new StringBuilder();
        int activeCount = 0;
        for (CallPolicy.IncomingTaskRule t : incoming) {
            if (t.isActive()) activeCount++;
            sig.append("I|").append(t.id).append('|').append(t.title).append('|').append(t.number)
                    .append('|').append(t.triggerMode).append('|').append(t.instruction)
                    .append('|').append(t.enabled).append('|').append(t.status).append(';');
        }
        for (ScheduledDialStore.Task d : dials) {
            if ("pending".equals(d.status)) activeCount++;
            sig.append("O|").append(d.id).append('|').append(d.number).append('|').append(d.name)
                    .append('|').append(d.goal).append('|').append(d.atMs).append('|').append(d.status)
                    .append('|').append(d.simSlot).append(';');
        }
        String key = sig.toString();
        if (!force && key.equals(lastCallTasksSignature)) return;
        lastCallTasksSignature = key;

        if (homeTasksCountBadge != null) {
            setText(homeTasksCountBadge, activeCount > 0
                    ? getString(R.string.dash_tasks_active_count, activeCount)
                    : getString(R.string.dash_tasks_idle_badge));
            homeTasksCountBadge.setTextColor(activeCount > 0 ? GREEN_TEXT : TEXT_DIM);
        }
        if (homeTasksListBox != null) renderCallTasksInto(homeTasksListBox, incoming, dials, true);
        if (settingsTasksListBox != null) renderCallTasksInto(settingsTasksListBox, incoming, dials, false);
    }

    private void renderCallTasksInto(LinearLayout box, List<CallPolicy.IncomingTaskRule> incoming,
                                     List<ScheduledDialStore.Task> dials, boolean isHome) {
        box.removeAllViews();
        if (incoming.isEmpty() && dials.isEmpty()) {
            TextView empty = text(getString(isHome ? R.string.dash_tasks_empty : R.string.call_tasks_empty),
                    12, TEXT_DIM, false);
            empty.setLineSpacing(dp(2), 1f);
            box.addView(empty);
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
        boolean first = true;

        for (CallPolicy.IncomingTaskRule t : incoming) {
            String titleStr = !t.title.isEmpty() ? t.title
                    : (!t.contactName.isEmpty() ? t.contactName
                    : (!t.number.isEmpty() ? t.number : getString(R.string.call_task_any_caller)));
            String stText;
            int stCol;
            if ("completed".equals(t.status)) {
                stText = getString(R.string.call_task_status_done);
                stCol = TEXT_DIM;
            } else if (t.enabled) {
                stText = getString(R.string.call_task_status_active);
                stCol = GREEN_TEXT;
            } else {
                stText = getString(R.string.call_task_status_paused);
                stCol = AMBER_TEXT;
            }

            if (isHome) {
                // 首页电话任务改为横向单行预览，点击弹窗查看详情并操作
                LinearLayout row = compactRowBox(t.isActive());
                row.setOnClickListener(v -> showIncomingTaskPreviewDialog(t));
                TextView typeTag = pillTag(getString(R.string.call_task_type_incoming),
                        t.isActive() ? GREEN_SURFACE : BUTTON, t.isActive() ? GREEN_TEXT : TEXT_DIM);
                LinearLayout.LayoutParams tlp = wrap();
                tlp.rightMargin = dp(6);
                row.addView(typeTag, tlp);

                TextView titleTv = text(titleStr, 13, TEXT, true);
                titleTv.setSingleLine(true);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView stTv = text(stText, 11, stCol, true);
                LinearLayout.LayoutParams slp = wrap();
                slp.leftMargin = dp(8);
                row.addView(stTv, slp);

                TextView arrow = text("▸", 12, TEXT_DIM, true);
                LinearLayout.LayoutParams alp = wrap();
                alp.leftMargin = dp(6);
                row.addView(arrow, alp);

                box.addView(row, first ? topMargin(0) : topMargin(6));
                first = false;
                continue;
            }

            LinearLayout item = taskItemBox(t.isActive());
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            TextView typeTag = pillTag(getString(R.string.call_task_type_incoming),
                    t.isActive() ? GREEN_SURFACE : BUTTON, t.isActive() ? GREEN_TEXT : TEXT_DIM);
            LinearLayout.LayoutParams tlp = wrap();
            tlp.rightMargin = dp(6);
            head.addView(typeTag, tlp);

            TextView titleTv = text(titleStr, 13, TEXT, true);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            head.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView stTv = text(stText, 11, stCol, true);
            LinearLayout.LayoutParams slp = wrap();
            slp.leftMargin = dp(8);
            head.addView(stTv, slp);
            item.addView(head);

            String targetLabel = t.number.isEmpty() ? getString(R.string.call_task_any_caller)
                    : (t.contactName.isEmpty() ? t.number : t.contactName + " (" + t.number + ")");
            String trigLabel = getString(CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE.equals(t.triggerMode)
                    ? R.string.call_task_trigger_immediate_short : R.string.call_task_trigger_timeout_short);
            String meta = targetLabel + " · " + trigLabel
                    + (t.oneShot ? " · " + getString(R.string.call_task_oneshot_short) : "");
            item.addView(text(meta, 11, TEXT_DIM, false), topMargin(4));
            if (!t.instruction.isEmpty()) {
                TextView instTv = text(t.instruction, 12, TEXT, false);
                instTv.setMaxLines(2);
                instTv.setEllipsize(TextUtils.TruncateAt.END);
                item.addView(instTv, topMargin(3));
            }

            LinearLayout ops = new LinearLayout(this);
            ops.setOrientation(LinearLayout.HORIZONTAL);
            ops.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            TextView toggleBtn = inlineAction(getString(t.enabled ? R.string.call_task_pause : R.string.call_task_resume),
                    t.enabled ? AMBER_TEXT : GREEN_TEXT, false);
            toggleBtn.setOnClickListener(v -> {
                CallManager.get(this).toggleIncomingTask(t.id, !t.enabled);
                refreshCallTasksUi(true);
            });
            TextView editBtn = inlineAction(getString(R.string.call_task_edit), BLUE, false);
            editBtn.setOnClickListener(v -> showIncomingTaskDialog(t));
            TextView delBtn = inlineAction(getString(R.string.call_task_delete), RED, true);
            delBtn.setOnClickListener(v -> {
                CallManager.get(this).deleteIncomingTask(t.id);
                refreshCallTasksUi(true);
            });
            ops.addView(toggleBtn, wrap());
            ops.addView(editBtn, wrap());
            ops.addView(delBtn, wrap());
            item.addView(ops, topMargin(4));

            box.addView(item, first ? topMargin(0) : topMargin(8));
            first = false;
        }

        for (ScheduledDialStore.Task d : dials) {
            boolean pending = "pending".equals(d.status);
            boolean paused = "paused".equals(d.status);
            String stText;
            int stCol;
            if (pending) {
                stText = getString(R.string.call_task_status_pending);
                stCol = GREEN_TEXT;
            } else if (paused) {
                stText = getString(R.string.call_task_status_paused);
                stCol = AMBER_TEXT;
            } else if ("cancelled".equals(d.status)) {
                stText = getString(R.string.call_task_status_cancelled);
                stCol = TEXT_DIM;
            } else if ("fired".equals(d.status)) {
                stText = getString(R.string.call_task_status_fired);
                stCol = BLUE;
            } else {
                stText = getString(R.string.call_task_status_failed);
                stCol = RED;
            }
            String when = d.atMs > 0L ? fmt.format(new Date(d.atMs)) : "";

            if (isHome) {
                LinearLayout row = compactRowBox(pending);
                row.setOnClickListener(v -> showScheduledDialPreviewDialog(d));
                TextView typeTag = pillTag(getString(R.string.call_task_type_dial),
                        pending ? 0xFF172638 : BUTTON, pending ? BLUE : TEXT_DIM);
                LinearLayout.LayoutParams tlp = wrap();
                tlp.rightMargin = dp(6);
                row.addView(typeTag, tlp);

                String shortTarget = (d.name != null && !d.name.isEmpty()) ? d.name : d.number;
                TextView titleTv = text(shortTarget, 13, TEXT, true);
                titleTv.setSingleLine(true);
                titleTv.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                if (!when.isEmpty()) {
                    TextView timeTv = text(when, 11, TEXT_DIM, false);
                    timeTv.setSingleLine(true);
                    LinearLayout.LayoutParams wlp = wrap();
                    wlp.leftMargin = dp(8);
                    row.addView(timeTv, wlp);
                }

                TextView stTv = text(stText, 11, stCol, true);
                LinearLayout.LayoutParams slp = wrap();
                slp.leftMargin = dp(6);
                row.addView(stTv, slp);

                TextView arrow = text("▸", 12, TEXT_DIM, true);
                LinearLayout.LayoutParams alp = wrap();
                alp.leftMargin = dp(6);
                row.addView(arrow, alp);

                box.addView(row, first ? topMargin(0) : topMargin(6));
                first = false;
                continue;
            }

            LinearLayout item = taskItemBox(pending);
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            TextView typeTag = pillTag(getString(R.string.call_task_type_dial),
                    pending ? 0xFF172638 : BUTTON, pending ? BLUE : TEXT_DIM);
            LinearLayout.LayoutParams tlp = wrap();
            tlp.rightMargin = dp(6);
            head.addView(typeTag, tlp);

            String target = (d.name != null && !d.name.isEmpty()) ? d.name + " (" + d.number + ")" : d.number;
            TextView titleTv = text(target, 13, TEXT, true);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            head.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView stTv = text(stText, 11, stCol, true);
            LinearLayout.LayoutParams slp = wrap();
            slp.leftMargin = dp(8);
            head.addView(stTv, slp);
            item.addView(head);

            String dialMeta = getString(R.string.call_task_dial_at, when);
            if (d.simSlot == CallPolicy.SIM_SLOT_1) {
                dialMeta = dialMeta + " · " + getString(R.string.call_sim_slot_1);
            } else if (d.simSlot == CallPolicy.SIM_SLOT_2) {
                dialMeta = dialMeta + " · " + getString(R.string.call_sim_slot_2);
            }
            item.addView(text(dialMeta, 11, TEXT_DIM, false), topMargin(4));
            if (d.goal != null && !d.goal.isEmpty()) {
                TextView goalTv = text(d.goal, 12, TEXT, false);
                goalTv.setMaxLines(2);
                goalTv.setEllipsize(TextUtils.TruncateAt.END);
                item.addView(goalTv, topMargin(3));
            }

            LinearLayout ops = new LinearLayout(this);
            ops.setOrientation(LinearLayout.HORIZONTAL);
            ops.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
            if (pending || paused) {
                TextView toggleBtn = inlineAction(getString(pending ? R.string.call_task_pause : R.string.call_task_resume),
                        pending ? AMBER_TEXT : GREEN_TEXT, false);
                toggleBtn.setOnClickListener(v -> {
                    boolean ok = CallManager.get(this).toggleScheduledDialPaused(d.id);
                    if (!ok && paused) {
                        Toast.makeText(this, R.string.call_task_past_time_edit, Toast.LENGTH_SHORT).show();
                        showScheduledDialDialog(d);
                        return;
                    }
                    refreshCallTasksUi(true);
                });
                ops.addView(toggleBtn, wrap());
            }
            TextView editBtn = inlineAction(getString(R.string.call_task_edit), BLUE, false);
            editBtn.setOnClickListener(v -> showScheduledDialDialog(d));
            ops.addView(editBtn, wrap());
            TextView cancelBtn = inlineAction(getString(pending || paused ? R.string.call_task_cancel : R.string.call_task_delete),
                    RED, true);
            cancelBtn.setOnClickListener(v -> {
                if (pending || paused) CallManager.get(this).cancelScheduledDial(d.id);
                else CallManager.get(this).deleteScheduledDial(d.id);
                refreshCallTasksUi(true);
            });
            ops.addView(cancelBtn, wrap());
            item.addView(ops, topMargin(4));

            box.addView(item, first ? topMargin(0) : topMargin(8));
            first = false;
        }
    }

    private void styleRecentCallFilters() {
        for (int i = 0; i < recentCallFilterBtns.length; i++) {
            TextView tv = recentCallFilterBtns[i];
            if (tv == null) continue;
            boolean active = (i == recentCallFilter);
            tv.setTextColor(active ? TEXT : TEXT_DIM);
            tv.setTypeface(null, active ? Typeface.BOLD : Typeface.NORMAL);
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(999));
            bg.setColor(active ? 0xFF1F3347 : BG);
            bg.setStroke(dp(1), active ? BLUE : STROKE);
            tv.setBackground(bg);
        }
    }

    private static boolean isScheduledOrTaskCall(CallHistory.Entry e) {
        if (e == null) return false;
        if (e.taskKind != null && !e.taskKind.isEmpty()) return true;
        return "incoming".equals(e.direction) && e.goal != null && !e.goal.trim().isEmpty();
    }

    /** 刷新主页「最近 AI 通话」卡片，支持按全部/呼入/呼出/计划任务分类筛选并展示日期时间。 */
    private void refreshRecentCallsUi(boolean force) {
        if (homeRecentCallsListBox == null) return;
        List<CallHistory.Entry> all = CallManager.get(this).recentHistory(50);
        List<CallHistory.Entry> filtered = new java.util.ArrayList<>();
        for (CallHistory.Entry e : all) {
            if (recentCallFilter == 1 && !"incoming".equals(e.direction)) continue;
            if (recentCallFilter == 2 && !"outgoing".equals(e.direction)) continue;
            if (recentCallFilter == 3 && !isScheduledOrTaskCall(e)) continue;
            filtered.add(e);
            if (filtered.size() >= 5) break;
        }
        StringBuilder sig = new StringBuilder();
        sig.append(recentCallFilter).append('#').append(all.size()).append(':');
        for (CallHistory.Entry e : filtered) {
            sig.append(e.id).append('|').append(e.endedAt).append('|').append(e.durationSec)
                    .append('|').append(e.taskKind).append('|')
                    .append(e.transcript != null ? e.transcript.length() : 0).append(';');
        }
        String key = sig.toString();
        if (!force && key.equals(lastRecentCallsSignature)) return;
        lastRecentCallsSignature = key;

        homeRecentCallsListBox.removeAllViews();
        if (homeRecentCallsClearBtn != null) {
            homeRecentCallsClearBtn.setVisibility(all.isEmpty() ? View.GONE : View.VISIBLE);
        }
        if (filtered.isEmpty()) {
            int emptyRes = all.isEmpty() ? R.string.dash_recent_calls_empty : R.string.dash_recent_calls_filter_empty;
            TextView empty = text(getString(emptyRes), 12, TEXT_DIM, false);
            empty.setLineSpacing(dp(2), 1f);
            homeRecentCallsListBox.addView(empty);
            return;
        }
        SimpleDateFormat fmt = new SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
        for (int i = 0; i < filtered.size(); i++) {
            CallHistory.Entry e = filtered.get(i);
            // 每条记录精简为横向单行，点击弹窗查看完整逐字稿与删除
            LinearLayout row = compactRowBox(false);
            row.setOnClickListener(v -> showCallTranscriptDialog(e));

            boolean out = "outgoing".equals(e.direction);
            TextView dirTag = pillTag(getString(out ? R.string.call_dir_outgoing : R.string.call_dir_incoming),
                    out ? 0xFF172638 : GREEN_SURFACE, out ? BLUE : GREEN_TEXT);
            LinearLayout.LayoutParams dlp = wrap();
            dlp.rightMargin = dp(6);
            row.addView(dirTag, dlp);

            if (isScheduledOrTaskCall(e)) {
                TextView taskTag = pillTag(getString(R.string.call_tag_task_short), AMBER_SURFACE, AMBER_TEXT);
                LinearLayout.LayoutParams tlp = wrap();
                tlp.rightMargin = dp(6);
                row.addView(taskTag, tlp);
            }

            String who = (e.name != null && !e.name.isEmpty()) ? e.name
                    : ((e.number != null && !e.number.isEmpty()) ? e.number : getString(R.string.call_unknown_caller));
            TextView whoTv = text(who, 13, TEXT, true);
            whoTv.setSingleLine(true);
            whoTv.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(whoTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            long ts = e.endedAt > 0L ? e.endedAt : e.startedAt;
            String meta = (ts > 0L ? fmt.format(new Date(ts)) + " · " : "") + e.durationSec + "s";
            TextView metaTv = text(meta, 11, TEXT_DIM, false);
            metaTv.setSingleLine(true);
            LinearLayout.LayoutParams mlp = wrap();
            mlp.leftMargin = dp(8);
            row.addView(metaTv, mlp);

            TextView arrow = text("▸", 12, TEXT_DIM, true);
            LinearLayout.LayoutParams alp = wrap();
            alp.leftMargin = dp(6);
            row.addView(arrow, alp);

            homeRecentCallsListBox.addView(row, i == 0 ? topMargin(0) : topMargin(6));
        }
    }

    private void confirmClearCallHistory() {
        int count = CallManager.get(this).recentHistory(200).size();
        if (count == 0) return;
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.dash_recent_calls_clear_title)
                .setMessage(getString(R.string.dash_recent_calls_clear_msg, count))
                .setPositiveButton(R.string.action_clear, (d, w) -> {
                    int removed = CallManager.get(this).clearCallHistory();
                    Toast.makeText(this, getString(R.string.dash_recent_calls_cleared, removed),
                            Toast.LENGTH_SHORT).show();
                    updateCallUi();
                    refreshRecentCallsUi(true);
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void showIncomingTaskPreviewDialog(CallPolicy.IncomingTaskRule t) {
        String titleStr = !t.title.isEmpty() ? t.title
                : (!t.contactName.isEmpty() ? t.contactName
                : (!t.number.isEmpty() ? t.number : getString(R.string.call_task_any_caller)));
        String targetLabel = t.number.isEmpty() ? getString(R.string.call_task_any_caller)
                : (t.contactName.isEmpty() ? t.number : t.contactName + " (" + t.number + ")");
        String trigLabel = getString(CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE.equals(t.triggerMode)
                ? R.string.call_task_trigger_immediate_short : R.string.call_task_trigger_timeout_short);
        String stText = "completed".equals(t.status) ? getString(R.string.call_task_status_done)
                : (t.enabled ? getString(R.string.call_task_status_active) : getString(R.string.call_task_status_paused));
        StringBuilder sb = new StringBuilder();
        sb.append(targetLabel).append(" · ").append(stText).append("\n");
        sb.append(getString(R.string.call_task_trigger_label)).append("：").append(trigLabel);
        if (t.oneShot) sb.append(" · ").append(getString(R.string.call_task_oneshot_short));
        if (!t.instruction.isEmpty()) {
            sb.append("\n\n").append(getString(R.string.call_task_incoming_inst_label)).append("：\n").append(t.instruction);
        }
        if (t.opening != null && !t.opening.isEmpty()) {
            sb.append("\n\n").append(getString(R.string.call_task_opening_label)).append("：\n").append(t.opening);
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(titleStr)
                .setMessage(sb.toString())
                .setPositiveButton(R.string.call_task_edit, (d, w) -> showIncomingTaskDialog(t))
                .setNeutralButton(t.enabled ? R.string.call_task_pause : R.string.call_task_resume, (d, w) -> {
                    CallManager.get(this).toggleIncomingTask(t.id, !t.enabled);
                    refreshCallTasksUi(true);
                })
                .setNegativeButton(R.string.call_task_delete, (d, w) -> {
                    CallManager.get(this).deleteIncomingTask(t.id);
                    refreshCallTasksUi(true);
                })
                .show();
    }

    private void showScheduledDialPreviewDialog(ScheduledDialStore.Task d) {
        boolean pending = "pending".equals(d.status);
        boolean paused = "paused".equals(d.status);
        String titleStr = (d.name != null && !d.name.isEmpty()) ? d.name : d.number;
        String target = (d.name != null && !d.name.isEmpty()) ? d.name + " (" + d.number + ")" : d.number;
        String stText = pending ? getString(R.string.call_task_status_pending)
                : paused ? getString(R.string.call_task_status_paused)
                : "cancelled".equals(d.status) ? getString(R.string.call_task_status_cancelled)
                : "fired".equals(d.status) ? getString(R.string.call_task_status_fired)
                : getString(R.string.call_task_status_failed);
        String simText = d.simSlot == CallPolicy.SIM_SLOT_1 ? getString(R.string.call_sim_slot_1)
                : d.simSlot == CallPolicy.SIM_SLOT_2 ? getString(R.string.call_sim_slot_2)
                : getString(R.string.call_sim_follow_default);
        StringBuilder sb = new StringBuilder();
        sb.append(target).append(" · ").append(stText);
        if (d.atMs > 0L) {
            String when = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(d.atMs));
            sb.append("\n").append(getString(R.string.call_task_dial_time_label)).append("：").append(when);
        }
        sb.append("\n").append(getString(R.string.call_task_dial_sim_label)).append("：").append(simText);
        if (d.goal != null && !d.goal.isEmpty()) {
            sb.append("\n\n").append(getString(R.string.call_task_dial_goal_label)).append("：\n").append(d.goal);
        }
        if (d.opening != null && !d.opening.isEmpty()) {
            sb.append("\n\n").append(getString(R.string.call_task_opening_label)).append("：\n").append(d.opening);
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(titleStr)
                .setMessage(sb.toString())
                .setPositiveButton(R.string.call_task_edit, (dlg, w) -> showScheduledDialDialog(d))
                .setNegativeButton(pending || paused ? R.string.call_task_cancel : R.string.call_task_delete, (dlg, w) -> {
                    if (pending || paused) CallManager.get(this).cancelScheduledDial(d.id);
                    else CallManager.get(this).deleteScheduledDial(d.id);
                    refreshCallTasksUi(true);
                });
        if (pending || paused) {
            builder.setNeutralButton(pending ? R.string.call_task_pause : R.string.call_task_resume, (dlg, w) -> {
                boolean ok = CallManager.get(this).toggleScheduledDialPaused(d.id);
                if (!ok && paused) {
                    Toast.makeText(this, R.string.call_task_past_time_edit, Toast.LENGTH_SHORT).show();
                    showScheduledDialDialog(d);
                    return;
                }
                refreshCallTasksUi(true);
            });
        }
        builder.show();
    }

    private void showCallTranscriptDialog(CallHistory.Entry e) {
        String who = (e.name != null && !e.name.isEmpty()) ? e.name
                : ((e.number != null && !e.number.isEmpty()) ? e.number : getString(R.string.call_unknown_caller));
        StringBuilder sb = new StringBuilder();
        long ts = e.endedAt > 0L ? e.endedAt : e.startedAt;
        if (ts > 0L) {
            sb.append(new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(new Date(ts)))
                    .append(" · ").append(e.durationSec).append("s\n");
        }
        if (e.summaryBrief != null && !e.summaryBrief.trim().isEmpty()) {
            sb.append(e.summaryBrief.trim()).append("\n");
        }
        if (e.goal != null && !e.goal.trim().isEmpty()) {
            sb.append(getString(R.string.call_transcript_goal, e.goal.trim())).append("\n");
        }
        sb.append("\n");
        if (e.transcript == null || e.transcript.length() == 0) {
            sb.append(getString(R.string.dash_recent_calls_no_transcript));
        } else {
            for (int i = 0; i < e.transcript.length(); i++) {
                JSONObject line = e.transcript.optJSONObject(i);
                if (line == null) continue;
                String role = "assistant".equals(line.optString("role"))
                        ? getString(R.string.call_role_ai) : getString(R.string.call_role_caller);
                String text = line.optString("text", "").trim();
                if (!text.isEmpty()) sb.append(role).append("：").append(text).append("\n\n");
            }
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(who)
                .setMessage(sb.toString().trim())
                .setPositiveButton(R.string.action_close, null)
                .setNegativeButton(R.string.action_delete, (d, w) -> {
                    CallManager.get(this).deleteCallHistory(e.id);
                    updateCallUi();
                    refreshRecentCallsUi(true);
                })
                .show();
    }

    private void showCreateCallTaskChooser() {
        String[] choices = {
            getString(R.string.call_task_create_incoming),
            getString(R.string.call_task_create_dial)
        };
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.call_task_create_title)
                .setItems(choices, (d, which) -> {
                    if (which == 0) showIncomingTaskDialog(null);
                    else showScheduledDialDialog(null);
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void showIncomingTaskDialog(CallPolicy.IncomingTaskRule existing) {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(8));
        sv.addView(box);

        EditText titleIn = field(existing != null ? existing.title : "",
                getString(R.string.call_task_incoming_title_hint), InputType.TYPE_CLASS_TEXT);
        box.addView(text(getString(R.string.call_task_incoming_title_label), 12, TEXT_DIM, true));
        box.addView(titleIn, fieldParams());

        final String[] pickedName = { existing != null ? existing.contactName : "" };
        final String[] pickedNumber = { existing != null ? existing.number : "" };
        EditText numIn = field(existing != null ? existing.number : "",
                getString(R.string.call_task_incoming_number_hint), InputType.TYPE_CLASS_PHONE);
        box.addView(text(getString(R.string.call_task_incoming_number_label), 12, TEXT_DIM, true), topMargin(10));
        LinearLayout numRow = new LinearLayout(this);
        numRow.setOrientation(LinearLayout.HORIZONTAL);
        numRow.setGravity(Gravity.CENTER_VERTICAL);
        numRow.addView(numIn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button pickOne = button(getString(R.string.call_task_pick_one), false);
        pickOne.setTextSize(12);
        pickOne.setMinHeight(dp(40));
        pickOne.setMinimumHeight(dp(40));
        pickOne.setOnClickListener(v -> pickSingleContactNumber(numIn, pickedName, pickedNumber));
        LinearLayout.LayoutParams plp = wrap();
        plp.leftMargin = dp(8);
        numRow.addView(pickOne, plp);
        box.addView(numRow, topMargin(6));

        Spinner trigSpinner = new Spinner(this);
        String[] trigs = {
            getString(R.string.call_task_trigger_immediate),
            getString(R.string.call_task_trigger_timeout)
        };
        trigSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, trigs));
        trigSpinner.setSelection(existing != null && CallPolicy.IncomingTaskRule.TRIGGER_TIMEOUT.equals(existing.triggerMode) ? 1 : 0);
        box.addView(text(getString(R.string.call_task_trigger_label), 12, TEXT_DIM, true), topMargin(10));
        box.addView(trigSpinner, fieldParams());

        EditText instIn = field(existing != null ? existing.instruction : "",
                getString(R.string.call_task_incoming_inst_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        box.addView(text(getString(R.string.call_task_incoming_inst_label), 12, TEXT_DIM, true), topMargin(10));
        box.addView(instIn, fieldParams());

        EditText openIn = field(existing != null ? existing.opening : "",
                getString(R.string.call_task_opening_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        box.addView(text(getString(R.string.call_task_opening_label), 12, TEXT_DIM, true), topMargin(10));
        box.addView(openIn, fieldParams());

        Switch oneShotSw = styledSwitch(existing != null && existing.oneShot);
        box.addView(settingRow(getString(R.string.call_task_oneshot_label),
                text(getString(R.string.call_task_oneshot_desc), 11, TEXT_DIM, false), oneShotSw), topMargin(10));

        Switch enabledSw = styledSwitch(existing == null || existing.enabled);
        box.addView(settingRow(getString(R.string.call_task_enabled_label),
                text(getString(R.string.call_task_enabled_desc), 11, TEXT_DIM, false), enabledSw), topMargin(8));

        AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(existing == null ? R.string.call_task_create_incoming : R.string.call_task_edit_incoming)
                .setView(sv)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_save, null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String title = titleIn.getText().toString().trim();
            String inst = instIn.getText().toString().trim();
            if (title.isEmpty() && inst.isEmpty()) {
                Toast.makeText(this, R.string.call_task_need_content, Toast.LENGTH_SHORT).show();
                return;
            }
            String trigger = trigSpinner.getSelectedItemPosition() == 0
                    ? CallPolicy.IncomingTaskRule.TRIGGER_IMMEDIATE
                    : CallPolicy.IncomingTaskRule.TRIGGER_TIMEOUT;
            String enteredNum = numIn.getText().toString().trim();
            String submitName = enteredNum.equals(pickedNumber[0]) ? pickedName[0] : "";
            CallManager.get(this).saveIncomingTask(
                    existing != null ? existing.id : null,
                    title,
                    enteredNum,
                    submitName,
                    trigger,
                    inst,
                    openIn.getText().toString().trim(),
                    enabledSw.isChecked(),
                    oneShotSw.isChecked());
            refreshCallTasksUi(true);
            Toast.makeText(this, R.string.call_task_saved, Toast.LENGTH_SHORT).show();
            dialog.dismiss();
        });
    }

    private void showScheduledDialDialog(ScheduledDialStore.Task existing) {
        ScrollView sv = new ScrollView(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(12), dp(20), dp(8));
        sv.addView(box);

        final String[] pickedName = { existing != null ? existing.name : "" };
        final String[] pickedNumber = { existing != null ? existing.number : "" };
        EditText numIn = field(existing != null ? existing.number : "",
                getString(R.string.call_task_dial_number_hint), InputType.TYPE_CLASS_PHONE);
        box.addView(text(getString(R.string.call_task_dial_number_label), 12, TEXT_DIM, true));
        LinearLayout numRow = new LinearLayout(this);
        numRow.setOrientation(LinearLayout.HORIZONTAL);
        numRow.setGravity(Gravity.CENTER_VERTICAL);
        numRow.addView(numIn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Button pickOne = button(getString(R.string.call_task_pick_one), false);
        pickOne.setTextSize(12);
        pickOne.setMinHeight(dp(40));
        pickOne.setMinimumHeight(dp(40));
        pickOne.setOnClickListener(v -> pickSingleContactNumber(numIn, pickedName, pickedNumber));
        LinearLayout.LayoutParams plp = wrap();
        plp.leftMargin = dp(8);
        numRow.addView(pickOne, plp);
        box.addView(numRow, topMargin(6));

        Calendar cal = Calendar.getInstance();
        if (existing != null && existing.atMs > System.currentTimeMillis() + 60_000L) {
            cal.setTimeInMillis(existing.atMs);
        } else {
            cal.add(Calendar.MINUTE, 10);
            cal.set(Calendar.SECOND, 0);
            cal.set(Calendar.MILLISECOND, 0);
        }
        SimpleDateFormat fmt = new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault());
        box.addView(text(getString(R.string.call_task_dial_time_label), 12, TEXT_DIM, true), topMargin(10));
        TextView timeVal = text(fmt.format(cal.getTime()), 14, GREEN_TEXT, true);
        box.addView(timeVal, topMargin(4));

        Button pickDateBtn = button(getString(R.string.call_task_pick_date), false);
        pickDateBtn.setTextSize(12);
        pickDateBtn.setOnClickListener(v -> new DatePickerDialog(this, (view, y, m, d) -> {
            cal.set(Calendar.YEAR, y);
            cal.set(Calendar.MONTH, m);
            cal.set(Calendar.DAY_OF_MONTH, d);
            timeVal.setText(fmt.format(cal.getTime()));
        }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).show());

        Button pickTimeBtn = button(getString(R.string.call_task_pick_time), false);
        pickTimeBtn.setTextSize(12);
        pickTimeBtn.setOnClickListener(v -> new TimePickerDialog(this, (view, h, min) -> {
            cal.set(Calendar.HOUR_OF_DAY, h);
            cal.set(Calendar.MINUTE, min);
            cal.set(Calendar.SECOND, 0);
            timeVal.setText(fmt.format(cal.getTime()));
        }, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show());
        box.addView(buttonRow(pickDateBtn, pickTimeBtn), topMargin(6));

        EditText goalIn = field(existing != null ? existing.goal : "",
                getString(R.string.call_task_dial_goal_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        box.addView(text(getString(R.string.call_task_dial_goal_label), 12, TEXT_DIM, true), topMargin(10));
        box.addView(goalIn, fieldParams());

        EditText openIn = field(existing != null ? existing.opening : "",
                getString(R.string.call_task_opening_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        box.addView(text(getString(R.string.call_task_opening_label), 12, TEXT_DIM, true), topMargin(10));
        box.addView(openIn, fieldParams());

        Spinner simSpinner = new Spinner(this);
        simSpinner.setAdapter(new ArrayAdapter<>(this, android.R.layout.simple_spinner_dropdown_item, simSlotLabels(true)));
        simSpinner.setSelection(existing != null ? CallPolicy.normalizeSimSlot(existing.simSlot) : CallPolicy.SIM_SLOT_DEFAULT);
        box.addView(text(getString(R.string.call_task_dial_sim_label), 12, TEXT_DIM, true), topMargin(10));
        box.addView(simSpinner, fieldParams());

        AlertDialog dialog = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(existing == null ? R.string.call_task_create_dial : R.string.call_task_edit_dial)
                .setView(sv)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_save, null)
                .create();
        dialog.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            String enteredNum = numIn.getText().toString().trim();
            // 手动改号后不沿用旧联系人姓名，由 CallManager 按新号码重新查找通讯录
            String submitName = enteredNum.equals(pickedNumber[0]) ? pickedName[0] : "";
            String err = CallManager.get(this).saveScheduledDial(
                    existing != null ? existing.id : null,
                    enteredNum,
                    submitName,
                    goalIn.getText().toString().trim(),
                    openIn.getText().toString().trim(),
                    cal.getTimeInMillis(),
                    simSpinner.getSelectedItemPosition());
            if ("invalid_number".equals(err)) {
                Toast.makeText(this, R.string.call_task_invalid_number, Toast.LENGTH_SHORT).show();
                return;
            }
            if ("past_time".equals(err)) {
                Toast.makeText(this, R.string.call_task_past_time, Toast.LENGTH_SHORT).show();
                return;
            }
            if ("not_found".equals(err)) {
                refreshCallTasksUi(true);
                Toast.makeText(this, R.string.call_task_not_found, Toast.LENGTH_SHORT).show();
                dialog.dismiss();
                return;
            }
            if (err != null) {
                refreshCallTasksUi(true);
                Toast.makeText(this, R.string.call_task_cannot_edit, Toast.LENGTH_SHORT).show();
                dialog.dismiss();
                return;
            }
            refreshCallTasksUi(true);
            Toast.makeText(this, R.string.call_task_saved, Toast.LENGTH_SHORT).show();
            dialog.dismiss();
        });
    }

    private String[] simSlotLabels(boolean forTask) {
        String s1 = getString(R.string.call_sim_slot_1);
        String s2 = getString(R.string.call_sim_slot_2);
        for (CallManager.SimCardInfo card : CallManager.get(this).listSimCards()) {
            if (card.slot == CallPolicy.SIM_SLOT_1 && !card.carrier.isEmpty()) s1 = s1 + " · " + card.carrier;
            if (card.slot == CallPolicy.SIM_SLOT_2 && !card.carrier.isEmpty()) s2 = s2 + " · " + card.carrier;
        }
        return new String[] {
            getString(forTask ? R.string.call_sim_follow_default : R.string.call_sim_default_system),
            s1,
            s2
        };
    }

    private void pickSingleContactNumber(EditText numField, String[] nameOut, String[] numberOut) {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestCallPermissions();
            Toast.makeText(this, R.string.settings_call_contacts_needed, Toast.LENGTH_SHORT).show();
            return;
        }
        List<String[]> rows = PhoneContacts.listContacts(this);
        if (rows.isEmpty()) {
            Toast.makeText(this, R.string.settings_call_contacts_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[rows.size()];
        for (int i = 0; i < rows.size(); i++) {
            labels[i] = rows.get(i)[0] + " (" + rows.get(i)[1] + ")";
        }
        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle(R.string.settings_call_pick_contacts)
                .setItems(labels, (d, idx) -> {
                    String num = rows.get(idx)[1];
                    numField.setText(num);
                    if (nameOut != null && nameOut.length > 0) nameOut[0] = rows.get(idx)[0];
                    if (numberOut != null && numberOut.length > 0) numberOut[0] = num.trim();
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    private void buildAboutBody(LinearLayout body) {
        // 1) 检查更新
        updateStatusText = text(getString(R.string.about_update_current, appVersionName()), 12, TEXT_DIM, false);
        updateStatusText.setLineSpacing(dp(2), 1f);
        checkUpdateBtn = button(getString(R.string.about_check_update_action), false);
        checkUpdateBtn.setOnClickListener(v -> runCheckUpdate());
        body.addView(settingRow(getString(R.string.about_check_update_title), updateStatusText, checkUpdateBtn), topMargin(2));

        addDivider(body, 12);

        // 2) 关于作者（指向作者 X 主页）
        TextView authorDesc = text(getString(R.string.about_author_desc, ReleaseCheck.AUTHOR_NAME, ReleaseCheck.AUTHOR_HANDLE),
                12, TEXT_DIM, false);
        authorDesc.setLineSpacing(dp(2), 1f);
        Button openXBtn = button(getString(R.string.about_author_open_x), false);
        openXBtn.setOnClickListener(v -> open(new Intent(Intent.ACTION_VIEW, Uri.parse(ReleaseCheck.AUTHOR_X_URL)), null));
        body.addView(settingRow(getString(R.string.about_author_title), authorDesc, openXBtn), topMargin(12));
    }

    private void runCheckUpdate() {
        if (checkingUpdate) return;
        checkingUpdate = true;
        if (checkUpdateBtn != null) checkUpdateBtn.setEnabled(false);
        if (updateStatusText != null) {
            updateStatusText.setTextColor(TEXT_DIM);
            setText(updateStatusText, getString(R.string.about_update_checking));
        }
        final String currentVer = appVersionName();
        Thread t = new Thread(() -> {
            try {
                ReleaseCheck.ReleaseInfo info = ReleaseCheck.fetchLatest(10_000);
                handler.post(() -> {
                    checkingUpdate = false;
                    if (checkUpdateBtn != null) checkUpdateBtn.setEnabled(true);
                    if (info == null) {
                        if (updateStatusText != null) {
                            updateStatusText.setTextColor(AMBER_TEXT);
                            setText(updateStatusText, getString(R.string.about_update_failed));
                        }
                        return;
                    }
                    if (ReleaseCheck.isNewer(currentVer, info.version)) {
                        saveCachedUpdate(info);
                        applyAvailableUpdateUi(info);
                        new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
                                .setTitle(getString(R.string.about_update_dialog_title, info.tag))
                                .setMessage(getString(R.string.about_update_dialog_msg, currentVer, info.tag))
                                .setPositiveButton(R.string.about_update_download, (d, w) -> openUpdateDownload(info))
                                .setNeutralButton(R.string.about_update_view_release, (d, w) ->
                                        open(new Intent(Intent.ACTION_VIEW, Uri.parse(info.pageUrl)), null))
                                .setNegativeButton(R.string.action_close, null)
                                .show();
                    } else {
                        clearAvailableUpdateUi(currentVer);
                    }
                });
            } catch (Exception e) {
                handler.post(() -> {
                    checkingUpdate = false;
                    if (checkUpdateBtn != null) checkUpdateBtn.setEnabled(true);
                    if (updateStatusText != null) {
                        updateStatusText.setTextColor(AMBER_TEXT);
                        setText(updateStatusText, getString(R.string.about_update_failed));
                    }
                });
            }
        }, "droidpod-release-check");
        t.setDaemon(true);
        t.start();
    }

    private android.content.SharedPreferences updatePrefs() {
        return getSharedPreferences("droidpod_update", MODE_PRIVATE);
    }

    private void saveCachedUpdate(ReleaseCheck.ReleaseInfo info) {
        updatePrefs().edit()
                .putString("tag", info.tag)
                .putString("version", info.version)
                .putString("download_url", info.downloadUrl)
                .putString("page_url", info.pageUrl)
                .putLong("last_check_ms", System.currentTimeMillis())
                .apply();
    }

    private void restoreCachedUpdate() {
        android.content.SharedPreferences sp = updatePrefs();
        String ver = sp.getString("version", "");
        String tag = sp.getString("tag", "");
        String dl = sp.getString("download_url", "");
        String page = sp.getString("page_url", "");
        String currentVer = appVersionName();
        if (!ver.isEmpty() && !dl.isEmpty() && ReleaseCheck.isNewer(currentVer, ver)) {
            applyAvailableUpdateUi(new ReleaseCheck.ReleaseInfo(
                    tag.isEmpty() ? "v" + ver : tag, ver, dl,
                    page.isEmpty() ? ReleaseCheck.RELEASES_PAGE : page));
        } else {
            clearAvailableUpdateUi(currentVer);
        }
    }

    private void applyAvailableUpdateUi(ReleaseCheck.ReleaseInfo info) {
        availableUpdate = info;
        String currentVer = appVersionName();
        if (aboutBadge != null) {
            setText(aboutBadge, getString(R.string.about_update_badge_new));
            aboutBadge.setTextColor(GREEN_TEXT);
        }
        if (updateStatusText != null) {
            updateStatusText.setTextColor(GREEN_TEXT);
            setText(updateStatusText, getString(R.string.about_update_available, info.tag, currentVer));
        }
        if (topUpdateBadge != null) {
            setText(topUpdateBadge, "● " + getString(R.string.top_update_badge, info.tag));
            topUpdateBadge.setVisibility(View.VISIBLE);
            startUpdateBadgeBlink();
        }
    }

    private void clearAvailableUpdateUi(String currentVer) {
        availableUpdate = null;
        if (aboutBadge != null) {
            setText(aboutBadge, "v" + currentVer);
            aboutBadge.setTextColor(TEXT_DIM);
        }
        if (updateStatusText != null) {
            updateStatusText.setTextColor(GREEN_TEXT);
            setText(updateStatusText, getString(R.string.about_update_latest, currentVer));
        }
        if (topUpdateBadge != null) {
            topUpdateBadge.clearAnimation();
            topUpdateBadge.setVisibility(View.GONE);
        }
        updatePrefs().edit().remove("version").remove("tag").remove("download_url").remove("page_url").apply();
    }

    private void startUpdateBadgeBlink() {
        if (topUpdateBadge == null || topUpdateBadge.getVisibility() != View.VISIBLE) return;
        topUpdateBadge.clearAnimation();
        android.view.animation.AlphaAnimation anim = new android.view.animation.AlphaAnimation(1.0f, 0.35f);
        anim.setDuration(850L);
        anim.setRepeatMode(android.view.animation.Animation.REVERSE);
        anim.setRepeatCount(android.view.animation.Animation.INFINITE);
        topUpdateBadge.startAnimation(anim);
    }

    /** 前台恢复时按 6 小时周期静默检查 GitHub 最新 Release，不打扰用户操作。 */
    private void maybeAutoCheckUpdate() {
        restoreCachedUpdate();
        long now = System.currentTimeMillis();
        long last = updatePrefs().getLong("last_check_ms", 0L);
        if (checkingUpdate || !ReleaseCheck.shouldAutoCheck(now, last, ReleaseCheck.AUTO_CHECK_INTERVAL_MS)) {
            return;
        }
        checkingUpdate = true;
        final String currentVer = appVersionName();
        Thread t = new Thread(() -> {
            try {
                ReleaseCheck.ReleaseInfo info = ReleaseCheck.fetchLatest(8_000);
                handler.post(() -> {
                    checkingUpdate = false;
                    updatePrefs().edit().putLong("last_check_ms", System.currentTimeMillis()).apply();
                    if (info == null) return;
                    if (ReleaseCheck.isNewer(currentVer, info.version)) {
                        saveCachedUpdate(info);
                        applyAvailableUpdateUi(info);
                    } else {
                        clearAvailableUpdateUi(currentVer);
                    }
                });
            } catch (Exception ignored) {
                handler.post(() -> checkingUpdate = false);
            }
        }, "droidpod-auto-update-check");
        t.setDaemon(true);
        t.start();
    }

    /**
     * 交给系统浏览器下载并安装更新，避免申报 REQUEST_INSTALL_PACKAGES
     * 与应用内自下载 APK（易与无障碍/通知权限组合触发安全拦截）。
     */
    private void openUpdateDownload(ReleaseCheck.ReleaseInfo info) {
        if (info == null) return;
        String url = (info.downloadUrl != null && !info.downloadUrl.isEmpty())
                ? info.downloadUrl : info.pageUrl;
        open(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), null);
    }

    private Switch styledSwitch(boolean checked) {
        int[][] states = {{android.R.attr.state_checked}, {}};
        Switch sw = new Switch(this);
        sw.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        sw.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        sw.setMinHeight(dp(44));
        sw.setChecked(checked);
        return sw;
    }

    private LinearLayout subPanel() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(12), dp(12), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(12));
        bg.setColor(BG);
        bg.setStroke(dp(1), STROKE);
        box.setBackground(bg);
        return box;
    }

    private LinearLayout taskItemBox(boolean active) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), dp(10), dp(12), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(BG);
        bg.setStroke(dp(1), active ? GREEN_STROKE : STROKE);
        box.setBackground(bg);
        return box;
    }

    /** 与首页「运行动态」一致的横向单行紧凑条容器。 */
    private LinearLayout compactRowBox(boolean active) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.HORIZONTAL);
        box.setGravity(Gravity.CENTER_VERTICAL);
        box.setPadding(dp(12), dp(9), dp(12), dp(9));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(BG);
        bg.setStroke(dp(1), active ? GREEN_STROKE : STROKE);
        box.setBackground(bg);
        return box;
    }

    private TextView pillTag(String label, int bgColor, int textColor) {
        TextView tv = text(label, 10, textColor, true);
        tv.setPadding(dp(6), dp(2), dp(6), dp(2));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(6));
        bg.setColor(bgColor);
        tv.setBackground(bg);
        return tv;
    }

    private void requestCallPermissions() {
        if (Build.VERSION.SDK_INT < 23) return;
        java.util.ArrayList<String> need = new java.util.ArrayList<>();
        String[] perms = {
            Manifest.permission.READ_PHONE_STATE, Manifest.permission.CALL_PHONE,
            Manifest.permission.READ_CONTACTS, Manifest.permission.RECORD_AUDIO
        };
        for (String p : perms) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) need.add(p);
        }
        if (!need.isEmpty()) requestPermissions(need.toArray(new String[0]), 71);
    }

    private void pickCallContacts(EditText allow) {
        if (checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            requestCallPermissions();
            Toast.makeText(this, R.string.settings_call_contacts_needed, Toast.LENGTH_SHORT).show();
            return;
        }
        java.util.List<String[]> rows = PhoneContacts.listContacts(this);
        if (rows.isEmpty()) {
            Toast.makeText(this, R.string.settings_call_contacts_empty, Toast.LENGTH_SHORT).show();
            return;
        }
        String[] labels = new String[rows.size()];
        boolean[] checked = new boolean[rows.size()];
        java.util.HashSet<String> current = new java.util.HashSet<>();
        for (String part : allow.getText().toString().split("[,;\\s]+")) {
            if (!part.trim().isEmpty()) current.add(part.trim());
        }
        for (int i = 0; i < rows.size(); i++) {
            labels[i] = rows.get(i)[0] + "  " + rows.get(i)[1];
            checked[i] = current.contains(rows.get(i)[1]);
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.settings_call_pick_contacts)
                .setMultiChoiceItems(labels, checked, (d, which, isChecked) -> checked[which] = isChecked)
                .setPositiveButton(R.string.action_save, (d, w) -> {
                    java.util.ArrayList<String> nums = new java.util.ArrayList<>();
                    for (int i = 0; i < rows.size(); i++) {
                        if (checked[i]) nums.add(rows.get(i)[1]);
                    }
                    allow.setText(TextUtils.join(",", nums));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    // ---- Scripts ------------------------------------------------------------

    private static final String[] SCRIPT_POLICIES = {"off", "saved_only", "run_approve_save", "full"};

    private void buildScriptsBody(LinearLayout card) {
        TextView desc = text(getString(R.string.settings_scripts_desc), 12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(2));

        scriptPolicyDetail = text("", 12, TEXT_DIM, false);
        scriptPolicyChange = inlineAction(getString(R.string.action_change), GREEN_TEXT, true);
        scriptPolicyChange.setOnClickListener(v -> chooseScriptPolicy());
        card.addView(settingRow(getString(R.string.settings_scripts_policy_label), scriptPolicyDetail,
                scriptPolicyChange), topMargin(10));
        scriptPolicyHint = text("", 12, HINT, false);
        scriptPolicyHint.setLineSpacing(dp(2), 1f);
        card.addView(scriptPolicyHint, topMargin(2));

        scriptTempBox = new LinearLayout(this);
        scriptTempBox.setGravity(Gravity.CENTER_VERTICAL);
        scriptTempBox.setPadding(dp(12), dp(4), dp(8), dp(4));
        GradientDrawable tbg = new GradientDrawable();
        tbg.setCornerRadius(dp(10));
        tbg.setColor(AMBER_SURFACE);
        tbg.setStroke(dp(1), AMBER_STROKE);
        scriptTempBox.setBackground(tbg);
        scriptTempText = text("", 12, AMBER_TEXT, true);
        scriptTempBox.addView(scriptTempText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView endNow = inlineAction(getString(R.string.action_end_now), AMBER_TEXT, true);
        endNow.setOnClickListener(v -> setScriptPolicy(null, true));
        scriptTempBox.addView(endNow, wrap());
        scriptTempBox.setVisibility(View.GONE);
        card.addView(scriptTempBox, topMargin(10));

        scriptsEmpty = text(getString(R.string.scripts_empty), 12, HINT, false);
        card.addView(scriptsEmpty, topMargin(12));

        scriptsListBox = new LinearLayout(this);
        scriptsListBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable lbg = new GradientDrawable();
        lbg.setCornerRadius(dp(10));
        lbg.setColor(BG);
        lbg.setStroke(dp(1), STROKE);
        scriptsListBox.setBackground(lbg);
        scriptsListBox.setVisibility(View.GONE);
        card.addView(scriptsListBox, topMargin(12));
    }

    private String scriptPolicyLabel(String policy) {
        switch (policy == null ? "" : policy) {
            case "off":
                return getString(R.string.script_policy_off);
            case "saved_only":
                return getString(R.string.script_policy_saved_only);
            case "run_approve_save":
                return getString(R.string.script_policy_run_approve_save);
            case "full":
                return getString(R.string.script_policy_full);
            default:
                return getString(R.string.script_policy_unknown);
        }
    }

    private String scriptPolicyHintText(String policy) {
        switch (policy == null ? "" : policy) {
            case "off":
                return getString(R.string.script_policy_off_hint);
            case "saved_only":
                return getString(R.string.script_policy_saved_only_hint);
            case "run_approve_save":
                return getString(R.string.script_policy_run_approve_save_hint);
            case "full":
                return getString(R.string.script_policy_full_hint);
            default:
                return "";
        }
    }

    /** Shows the script policy and the saved scripts as tsfunnel last reported them. */
    private void renderScripts(BridgeState st) {
        if (scriptsBadge == null) return;
        boolean known = !st.scriptPolicy.isEmpty();
        long now = System.currentTimeMillis();
        boolean temp = known && st.tempPolicyUntil > now && !st.effectiveScriptPolicy.equals(st.scriptPolicy);
        String effective = known ? st.effectiveScriptPolicy : "";
        setText(scriptsBadge, known ? scriptPolicyLabel(effective) : "");
        scriptsBadge.setTextColor("full".equals(effective) ? AMBER_TEXT : "off".equals(effective) ? TEXT_DIM : GREEN_TEXT);
        setText(scriptPolicyDetail, scriptPolicyLabel(st.scriptPolicy));
        setText(scriptPolicyHint, scriptPolicyHintText(st.scriptPolicy));
        setEnabled(scriptPolicyChange, known);
        scriptTempBox.setVisibility(temp ? View.VISIBLE : View.GONE);
        if (temp) {
            String until = android.text.format.DateFormat.getTimeFormat(this).format(new Date(st.tempPolicyUntil));
            setText(scriptTempText, getString(R.string.scripts_temp_banner, until));
        }

        List<BridgeState.SavedScript> scripts = st.savedScripts;
        SettingAccordion scriptsAcc = accordions.get(SEC_SCRIPTS);
        if (scriptsAcc != null) {
            scriptsAcc.setSummary(getString(R.string.settings_scripts_summary,
                    scriptPolicyLabel(known ? effective : st.scriptPolicy), scripts.size()));
        }
        scriptsEmpty.setVisibility(known && scripts.isEmpty() ? View.VISIBLE : View.GONE);
        scriptsListBox.setVisibility(scripts.isEmpty() ? View.GONE : View.VISIBLE);
        StringBuilder sig = new StringBuilder();
        for (BridgeState.SavedScript sc : scripts) {
            sig.append(sc.name).append('|').append(sc.description).append('|').append(sc.approved)
                    .append('|').append(sc.enabled).append('|').append(sc.runCount).append('\n');
        }
        String nextSig = sig.toString();
        if (nextSig.equals(lastScriptsSignature)) return;
        lastScriptsSignature = nextSig;
        scriptsListBox.removeAllViews();
        for (int i = 0; i < scripts.size(); i++) {
            if (i > 0) {
                View sep = new View(this);
                sep.setBackgroundColor(STROKE);
                scriptsListBox.addView(sep, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));
            }
            scriptsListBox.addView(buildScriptRow(scripts.get(i)));
        }
    }

    private String scriptMeta(BridgeState.SavedScript sc) {
        StringBuilder meta = new StringBuilder();
        meta.append(getString(sc.approved ? R.string.script_meta_approved : R.string.script_meta_not_approved));
        if (!sc.enabled) meta.append(" · ").append(getString(R.string.script_meta_disabled));
        meta.append(" · ").append(getString(R.string.script_meta_runs, (int) Math.min(Integer.MAX_VALUE, sc.runCount)));
        if (!sc.createdBy.isEmpty()) meta.append(" · ").append(getString(R.string.script_meta_by, sc.createdBy));
        return meta.toString();
    }

    private View buildScriptRow(BridgeState.SavedScript sc) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(12), dp(10), dp(12), dp(10));
        TextView name = text(sc.name, 14, sc.enabled ? TEXT : TEXT_DIM, true);
        name.setSingleLine(true);
        name.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(name);
        if (!sc.description.isEmpty()) {
            TextView d = text(sc.description, 12, TEXT_DIM, false);
            d.setMaxLines(2);
            d.setEllipsize(TextUtils.TruncateAt.END);
            row.addView(d, topMargin(2));
        }
        TextView meta = text(scriptMeta(sc), 12, sc.approved ? GREEN_TEXT : AMBER_TEXT, false);
        meta.setSingleLine(true);
        meta.setEllipsize(TextUtils.TruncateAt.END);
        row.addView(meta, topMargin(2));
        row.setClickable(true);
        row.setContentDescription(sc.name + ". " + scriptMeta(sc));
        row.setOnClickListener(v -> showScript(sc));
        return row;
    }

    private void chooseScriptPolicy() {
        String current = BridgeState.get().scriptPolicy;
        String[] labels = new String[SCRIPT_POLICIES.length];
        int checked = -1;
        for (int i = 0; i < SCRIPT_POLICIES.length; i++) {
            labels[i] = scriptPolicyLabel(SCRIPT_POLICIES[i]);
            if (SCRIPT_POLICIES[i].equals(current)) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_script_policy_title)
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    dialog.dismiss();
                    String chosen = SCRIPT_POLICIES[which];
                    if (chosen.equals(current)) return;
                    if ("full".equals(chosen)) {
                        new AlertDialog.Builder(this)
                                .setTitle(R.string.dialog_script_full_title)
                                .setMessage(R.string.dialog_script_full_message)
                                .setNegativeButton(R.string.action_cancel, null)
                                .setPositiveButton(R.string.action_allow, (d2, w2) -> setScriptPolicy(chosen, false))
                                .show();
                    } else {
                        setScriptPolicy(chosen, false);
                    }
                })
                .setNegativeButton(R.string.action_cancel, null)
                .show();
    }

    /** Sets the policy (null keeps it) and/or ends a temporary elevation, off the main thread. */
    private void setScriptPolicy(String policy, boolean clearTemp) {
        new Thread(() -> {
            String message;
            try {
                ControlClient.setScriptPolicy(policy, clearTemp);
                message = policy != null
                        ? getString(R.string.toast_script_policy_set, scriptPolicyLabel(policy))
                        : getString(R.string.toast_script_temp_ended);
            } catch (Exception e) {
                message = getString(R.string.toast_script_unreachable);
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-script-policy").start();
    }

    /**
     * The script's code, read on the phone, with its switches. Every switch
     * carries the hash of the code shown, so a script an agent replaced in the
     * meantime is never approved, enabled or deleted unseen; Approve stays off
     * until the code is on screen.
     */
    private void showScript(BridgeState.SavedScript sc) {
        ScrollView box = new ScrollView(this);
        TextView code = text(getString(R.string.script_loading_code), 12, TEXT, false);
        code.setTypeface(Typeface.MONOSPACE);
        code.setPadding(dp(20), dp(8), dp(20), dp(8));
        box.addView(code);
        // The hash of the code on screen; until it loads, the one in the list.
        final String[] shownHash = {sc.codeHash};
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(sc.name)
                .setView(box)
                .setPositiveButton(sc.approved ? R.string.action_withdraw_approval : R.string.action_approve,
                        (d, w) -> updateScript(sc, shownHash[0], !sc.approved, null))
                .setNeutralButton(sc.enabled ? R.string.action_disable : R.string.action_enable,
                        (d, w) -> updateScript(sc, shownHash[0], null, !sc.enabled))
                .setNegativeButton(R.string.action_delete, (d, w) -> confirmDeleteScript(sc, shownHash[0]))
                .show();
        android.widget.Button approve = dialog.getButton(AlertDialog.BUTTON_POSITIVE);
        if (!sc.approved && approve != null) approve.setEnabled(false);
        new Thread(() -> {
            String text;
            String hash = "";
            try {
                ControlClient.ScriptCode c = ControlClient.scriptCode(sc.name);
                text = c.code;
                hash = c.hash;
            } catch (Exception e) {
                text = getString(R.string.toast_script_unreachable);
            }
            final String shown = text;
            final String loadedHash = hash;
            runOnUiThread(() -> {
                if (!dialog.isShowing()) return;
                code.setText(shown);
                if (!loadedHash.isEmpty()) {
                    shownHash[0] = loadedHash;
                    if (approve != null) approve.setEnabled(true);
                }
            });
        }, "droidpod-script-code").start();
    }

    private void updateScript(BridgeState.SavedScript sc, String codeHash, Boolean approved, Boolean enabled) {
        new Thread(() -> {
            int failure;
            try {
                ControlClient.updateScript(sc.name, codeHash, approved, enabled);
                failure = 0;
            } catch (ControlClient.ScriptChangedException e) {
                failure = R.string.toast_script_changed;
            } catch (Exception e) {
                failure = R.string.toast_script_unreachable;
            }
            final int message = failure;
            runOnUiThread(() -> {
                if (message != 0) Toast.makeText(this, message, Toast.LENGTH_LONG).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-script-update").start();
    }

    private void confirmDeleteScript(BridgeState.SavedScript sc, String codeHash) {
        new AlertDialog.Builder(this)
                .setTitle(getString(R.string.dialog_delete_script_title, sc.name))
                .setMessage(R.string.dialog_delete_script_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_delete, (d, w) -> deleteScript(sc, codeHash))
                .show();
    }

    private void deleteScript(BridgeState.SavedScript sc, String codeHash) {
        new Thread(() -> {
            String message;
            try {
                ControlClient.deleteScript(sc.name, codeHash);
                message = getString(R.string.toast_script_deleted, sc.name);
            } catch (ControlClient.ScriptChangedException e) {
                message = getString(R.string.toast_script_changed);
            } catch (Exception e) {
                message = getString(R.string.toast_script_unreachable);
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_SHORT).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-script-delete").start();
    }

    private void unlockPairing() {
        setEnabled(pairingUnlockLink, false);
        new Thread(() -> {
            String message;
            try {
                ControlClient.unlockPairing();
                message = getString(R.string.toast_pairing_unlocked);
            } catch (Exception e) {
                message = getString(R.string.toast_pairing_unlock_unreachable);
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                setEnabled(pairingUnlockLink, true);
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-pairing-unlock").start();
    }

    private void confirmRevokeAll() {
        new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_revoke_all_title)
                .setMessage(R.string.dialog_revoke_all_message)
                .setNegativeButton(R.string.action_cancel, null)
                .setPositiveButton(R.string.action_revoke_all, (dialog, which) -> revokeAll())
                .show();
    }

    private void revokeAll() {
        setEnabled(revokeButton, false);
        new Thread(() -> {
            String message;
            try {
                int revoked = ControlClient.revokeAll();
                me.hyunseob.droidpod.skills.SkillStore.get(this).revokeAllClients();
                message = getResources().getQuantityString(R.plurals.toast_revoked_all, revoked, revoked);
            } catch (Exception e) {
                message = getString(R.string.toast_revoke_unreachable);
            }
            final String toast = message;
            runOnUiThread(() -> {
                Toast.makeText(this, toast, Toast.LENGTH_LONG).show();
                ControlClient.pollControl(this);
                updateUi();
            });
        }, "droidpod-revoke").start();
    }

    private void saveHostname() {
        String host = SetupExtras.cleanHostname(hostInput.getText().toString());
        if (host.isEmpty()) {
            Toast.makeText(this, R.string.toast_hostname_invalid, Toast.LENGTH_SHORT).show();
            return;
        }
        hostInput.setText(host);
        hostInput.clearFocus();
        Intent svc = new Intent(this, BridgeService.class);
        svc.putExtra(Prefs.KEY_HOSTNAME, host);
        svc.putExtra(BridgeService.EXTRA_FORCE_RESTART, true);
        startForegroundService(svc);
        Toast.makeText(this, getString(R.string.toast_hostname_restarting, host), Toast.LENGTH_SHORT).show();
    }

    private void switchMode(String mode) {
        if (mode.equals(Prefs.networkMode(this))) return;
        BridgeService.setNetworkMode(this, mode);
        updateUi();
        Toast.makeText(this, Prefs.MODE_TAILNET.equals(mode)
                ? R.string.toast_mode_tailnet
                : R.string.toast_mode_funnel, Toast.LENGTH_SHORT).show();
    }

    /** Stores what the webhook fields hold. Returns false, with a toast, when the URL cannot be used. */
    private boolean saveWebhook(boolean announce) {
        String url = webhookUrlInput.getText().toString().trim();
        String secret = webhookSecretInput.getText().toString().trim();
        String packages = webhookPackagesInput.getText().toString().trim();
        if (!url.isEmpty() && !Prefs.looksLikeWebhookUrl(url)) {
            Toast.makeText(this, R.string.toast_webhook_url_invalid, Toast.LENGTH_SHORT).show();
            return false;
        }
        Prefs.saveWebhook(this, url, secret, packages);
        webhookUrlInput.setText(url);
        webhookSecretInput.setText(secret);
        webhookPackagesInput.setText(Prefs.webhookPackages(this));
        for (EditText e : new EditText[] {webhookUrlInput, webhookSecretInput, webhookPackagesInput}) {
            e.clearFocus();
        }
        if (announce) {
            Toast.makeText(this, url.isEmpty() ? R.string.toast_webhook_off : R.string.toast_webhook_saved,
                    Toast.LENGTH_SHORT).show();
        }
        updateUi();
        return true;
    }

    /** Saves the fields first, so the test always exercises what is on screen. */
    private void sendTestWebhook() {
        if (webhookTesting || !saveWebhook(false)) return;
        if (Prefs.webhookUrl(this).isEmpty()) {
            Toast.makeText(this, R.string.toast_webhook_add_url_first, Toast.LENGTH_SHORT).show();
            return;
        }
        webhookTesting = true;
        updateUi();
        new Thread(() -> {
            Webhooks.sendTestWebhook(this);
            runOnUiThread(() -> {
                webhookTesting = false;
                updateUi();
            });
        }, "droidpod-webhook-test").start();
    }

    /** 构建「本地极速代理（phone_agent）」设置卡片展开区。 */
    private void buildLocalAgentBody(LinearLayout body) {
        TextView desc = text(getString(R.string.settings_local_agent_desc), 12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);

        int[][] states = {{android.R.attr.state_checked}, {}};
        localAgentSwitch = new Switch(this);
        localAgentSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        localAgentSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        localAgentSwitch.setMinHeight(dp(48));
        localAgentSwitch.setChecked(LocalAgentPrefs.isEnabled(this));
        localAgentSwitch.setContentDescription(getString(R.string.settings_local_agent_enable));
        localAgentSwitch.setOnCheckedChangeListener((v, on) -> saveLocalAgent(false));
        body.addView(settingRow(getString(R.string.settings_local_agent_enable), desc, localAgentSwitch), topMargin(2));

        body.addView(text(getString(R.string.settings_local_agent_presets), 12, TEXT_DIM, true), topMargin(10));
        LinearLayout row1 = new LinearLayout(this);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.addView(agentPresetChip("DeepSeek", "https://api.deepseek.com/v1", "deepseek-chat"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        View gap1 = new View(this);
        row1.addView(gap1, new LinearLayout.LayoutParams(dp(8), 1));
        row1.addView(agentPresetChip(getString(R.string.local_agent_preset_minicpm),
                "https://api.siliconflow.cn/v1", "openbmb/MiniCPM4-8B"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(row1, topMargin(6));

        LinearLayout row2 = new LinearLayout(this);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.addView(agentPresetChip(getString(R.string.local_agent_preset_ark),
                "https://ark.cn-beijing.volces.com/api/v3", "doubao-seed-1-6-flash"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        View gap2 = new View(this);
        row2.addView(gap2, new LinearLayout.LayoutParams(dp(8), 1));
        row2.addView(agentPresetChip(getString(R.string.local_agent_preset_ollama),
                "http://192.168.1.2:11434/v1", "minicpm-v"),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        body.addView(row2, topMargin(8));

        body.addView(text(getString(R.string.settings_local_agent_url_label), 13, TEXT_DIM, true), topMargin(12));
        localAgentUrlInput = field(LocalAgentPrefs.baseUrl(this), "https://api.deepseek.com/v1",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        body.addView(localAgentUrlInput, fieldParams());

        body.addView(text(getString(R.string.settings_local_agent_model_label), 13, TEXT_DIM, true), topMargin(12));
        localAgentModelInput = field(LocalAgentPrefs.model(this), "deepseek-chat",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        body.addView(localAgentModelInput, fieldParams());

        body.addView(text(getString(R.string.settings_local_agent_key_label), 13, TEXT_DIM, true), topMargin(12));
        String keyHint = getString(LocalAgentPrefs.hasApiKey(this)
                ? R.string.settings_local_agent_key_saved_hint
                : R.string.settings_local_agent_key_hint);
        localAgentKeyInput = field("", keyHint,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        body.addView(localAgentKeyInput, fieldParams());

        Button saveBtn = button(getString(R.string.action_save), false);
        saveBtn.setOnClickListener(v -> saveLocalAgent(true));
        localAgentTestButton = button(getString(R.string.action_test_connection), false);
        localAgentTestButton.setOnClickListener(v -> testLocalAgentConnection());
        body.addView(buttonRow(saveBtn, localAgentTestButton), topMargin(14));

        localAgentStatusText = text("", 12, TEXT_DIM, false);
        localAgentStatusText.setLineSpacing(dp(2), 1f);
        body.addView(localAgentStatusText, topMargin(10));
    }

    private TextView agentPresetChip(String label, String url, String model) {
        TextView chip = text(label, 12, TEXT, false);
        chip.setGravity(Gravity.CENTER);
        chip.setPadding(dp(8), dp(8), dp(8), dp(8));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(10));
        bg.setColor(0xFF1F242C);
        bg.setStroke(dp(1), BUTTON_STROKE);
        chip.setBackground(bg);
        chip.setSingleLine(true);
        chip.setEllipsize(TextUtils.TruncateAt.END);
        chip.setOnClickListener(v -> {
            localAgentUrlInput.setText(url);
            localAgentModelInput.setText(model);
            setText(localAgentStatusText, getString(R.string.local_agent_preset_applied, label));
            localAgentStatusText.setTextColor(TEXT_DIM);
        });
        return chip;
    }

    private boolean saveLocalAgent(boolean announce) {
        if (localAgentUrlInput == null || localAgentModelInput == null || localAgentKeyInput == null) {
            return false;
        }
        boolean enabled = localAgentSwitch != null && localAgentSwitch.isChecked();
        String url = LocalAgentPrefs.normalizeBaseUrl(localAgentUrlInput.getText().toString());
        String model = localAgentModelInput.getText().toString().trim();
        String enteredKey = localAgentKeyInput.getText().toString().trim();
        if (!url.isEmpty() && !SafeUrls.looksLikeAgentBaseUrl(url)) {
            Toast.makeText(this, R.string.toast_local_agent_url_invalid, Toast.LENGTH_SHORT).show();
            return false;
        }
        try {
            LocalAgentPrefs.save(this, enabled, url, model, enteredKey.isEmpty() ? null : enteredKey, false);
            localAgentUrlInput.setText(url);
            localAgentModelInput.setText(model);
            if (!enteredKey.isEmpty()) {
                localAgentKeyInput.setText("");
                localAgentKeyInput.setHint(getString(R.string.settings_local_agent_key_saved_hint));
            }
            for (EditText e : new EditText[] {localAgentUrlInput, localAgentModelInput, localAgentKeyInput}) {
                e.clearFocus();
            }
        } catch (Exception e) {
            Toast.makeText(this, R.string.toast_local_agent_save_failed, Toast.LENGTH_SHORT).show();
            return false;
        }
        ControlClient.controlPool.execute(() -> {
            try {
                ControlClient.pushLocalAgentConfig(this);
            } catch (Exception ignored) {
            }
        });
        if (announce) {
            Toast.makeText(this, R.string.toast_local_agent_saved, Toast.LENGTH_SHORT).show();
        }
        updateLocalAgentUi();
        return true;
    }

    private void testLocalAgentConnection() {
        if (localAgentTesting || !saveLocalAgent(false)) return;
        String url = LocalAgentPrefs.baseUrl(this);
        String model = LocalAgentPrefs.model(this);
        String key = LocalAgentPrefs.apiKey(this);
        if (url.isEmpty() || model.isEmpty()) {
            Toast.makeText(this, R.string.toast_local_agent_fill_first, Toast.LENGTH_SHORT).show();
            return;
        }
        localAgentTesting = true;
        setEnabled(localAgentTestButton, false);
        setText(localAgentStatusText, getString(R.string.local_agent_testing));
        localAgentStatusText.setTextColor(TEXT_DIM);
        new Thread(() -> {
            String msg;
            boolean ok = false;
            try {
                JSONObject res = ControlClient.testLocalAgent(url, model, key);
                ok = res.optBoolean("ok", false);
                if (ok) {
                    long ms = res.optLong("latency_ms", 0L);
                    String reply = res.optString("reply", "OK");
                    msg = getString(R.string.local_agent_test_ok, ms, reply);
                } else {
                    String err = res.optString("error", "HTTP " + res.optInt("http_status", 0));
                    msg = getString(R.string.local_agent_test_fail, err);
                }
            } catch (Exception e) {
                msg = getString(R.string.local_agent_test_fail, String.valueOf(e.getMessage()));
            }
            final boolean finalOk = ok;
            final String finalMsg = msg;
            runOnUiThread(() -> {
                localAgentTesting = false;
                setEnabled(localAgentTestButton, true);
                setText(localAgentStatusText, finalMsg);
                localAgentStatusText.setTextColor(finalOk ? GREEN_TEXT : AMBER_TEXT);
            });
        }, "droidpod-local-agent-test").start();
    }

    private void updateLocalAgentUi() {
        SettingAccordion acc = accordions.get(SEC_LOCAL_AGENT);
        if (acc == null || localAgentBadge == null) return;
        boolean enabled = LocalAgentPrefs.isEnabled(this);
        boolean configured = LocalAgentPrefs.isConfigured(this);
        String model = LocalAgentPrefs.model(this);
        if (enabled && configured) {
            setText(localAgentBadge, getString(R.string.local_agent_badge_on));
            localAgentBadge.setTextColor(GREEN_TEXT);
            acc.setSummary(getString(R.string.local_agent_summary_on, model));
        } else if (configured) {
            setText(localAgentBadge, getString(R.string.local_agent_badge_off));
            localAgentBadge.setTextColor(TEXT_DIM);
            acc.setSummary(getString(R.string.local_agent_summary_off, model));
        } else {
            setText(localAgentBadge, getString(R.string.local_agent_badge_unconfigured));
            localAgentBadge.setTextColor(TEXT_DIM);
            acc.setSummary(getString(R.string.local_agent_summary_unconfigured));
        }
    }

    private List<me.hyunseob.droidpod.skills.SkillMemoryUi.ClientOption> buildSkillClientOptions() {
        List<me.hyunseob.droidpod.skills.SkillMemoryUi.ClientOption> list = new java.util.ArrayList<>();
        for (BridgeState.ConnectedClient cc : BridgeState.get().connectedClients) {
            if (cc == null || cc.clientId == null || cc.clientId.isEmpty()) continue;
            String label = (cc.clientName != null && !cc.clientName.trim().isEmpty())
                    ? cc.clientName.trim()
                    : cc.clientId;
            list.add(new me.hyunseob.droidpod.skills.SkillMemoryUi.ClientOption(cc.clientId, label));
        }
        return list;
    }

    private void updateSkillMemoryUi() {
        SettingAccordion acc = accordions.get(SEC_SKILL_MEMORY);
        if (acc == null || skillMemoryBadge == null) return;
        org.json.JSONObject stats = me.hyunseob.droidpod.skills.SkillStore.get(this).getOverviewStats();
        boolean on = stats.optBoolean("auto_learn", false) || stats.optBoolean("auto_replay", false);
        boolean defaultAll = stats.optBoolean("default_allow_all", false);
        int grants = stats.optInt("grant_count", 0);
        int enabled = stats.optInt("enabled_count", 0);
        if (on) {
            setText(skillMemoryBadge, getString(R.string.local_agent_badge_on));
            skillMemoryBadge.setTextColor(GREEN_TEXT);
            acc.setSummary(defaultAll
                    ? getString(R.string.skill_summary_default_all_on, enabled)
                    : getString(R.string.skill_summary_on, grants, enabled));
        } else {
            setText(skillMemoryBadge, getString(R.string.local_agent_badge_off));
            skillMemoryBadge.setTextColor(TEXT_DIM);
            acc.setSummary(defaultAll
                    ? getString(R.string.skill_summary_default_all_off, enabled)
                    : getString(R.string.skill_summary_off, grants, enabled));
        }
    }

    private void bindPrompt(Button button, String prompt) {
        button.setVisibility(prompt == null ? View.GONE : View.VISIBLE);
        button.setOnClickListener(prompt == null ? null : v -> copy(getString(R.string.clipboard_agent_prompt), prompt, false));
    }

    private void copy(String what, String value, boolean sensitive) {
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm == null || value == null || value.isEmpty()) return;
        ClipData clip = ClipData.newPlainText(what, value);
        if (sensitive && Build.VERSION.SDK_INT >= 33) {
            PersistableBundle extras = new PersistableBundle();
            extras.putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true);
            clip.getDescription().setExtras(extras);
        }
        cm.setPrimaryClip(clip);
        if (Build.VERSION.SDK_INT < 33) {
            Toast.makeText(this, getString(R.string.toast_copied, what), Toast.LENGTH_SHORT).show();
        }
    }

    /** Opens a sign-in or help link, and only one that is on tailscale.com over https. */
    private void openTailscale(String url) {
        if (!SafeUrls.isTailscale(url)) {
            Toast.makeText(this, R.string.toast_not_tailscale_link, Toast.LENGTH_SHORT).show();
            return;
        }
        open(new Intent(Intent.ACTION_VIEW, Uri.parse(url)), null);
    }

    private void open(Intent intent, Intent fallback) {
        try {
            startActivity(intent);
        } catch (RuntimeException e) {
            if (fallback != null) {
                open(fallback, null);
            } else {
                Toast.makeText(this, R.string.toast_cannot_open_screen, Toast.LENGTH_SHORT).show();
            }
        }
    }

    private Uri packageUri() {
        return Uri.parse("package:" + getPackageName());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        handleIncomingIntent(intent);
    }

    /**
     * Tailscale settings can arrive as extras on the intent that opens the
     * app, which is how adb provisions a device. This is the launcher
     * activity, so any other app on the phone can send the same intent: the
     * settings are only offered here, and applied when the user confirms.
     */
    private void handleIncomingIntent(Intent intent) {
        if (intent == null) return;
        String rawHost = intent.getStringExtra(Prefs.KEY_HOSTNAME);
        String rawKey = intent.getStringExtra(Prefs.KEY_AUTHKEY);
        if (rawHost == null && rawKey == null) return;
        // Offer them once: not again when the activity is rebuilt.
        intent.removeExtra(Prefs.KEY_HOSTNAME);
        intent.removeExtra(Prefs.KEY_AUTHKEY);

        String host = SetupExtras.cleanHostname(rawHost);
        String key = rawKey == null ? "" : rawKey.trim();
        if (!key.isEmpty() && !SetupExtras.isAuthKey(key)) {
            Toast.makeText(this, R.string.toast_ignored_bad_authkey, Toast.LENGTH_LONG).show();
            key = "";
        }
        SharedPreferences sp = getSharedPreferences(Prefs.PREFS, MODE_PRIVATE);
        boolean newHost = !host.isEmpty()
                && !host.equals(sp.getString(Prefs.KEY_HOSTNAME, Prefs.DEFAULT_HOSTNAME));
        if (!newHost && key.isEmpty()) return;
        if (pendingSetupDialog != null) pendingSetupDialog.dismiss();

        StringBuilder message = new StringBuilder(getString(R.string.dialog_incoming_intro)).append("\n");
        if (newHost) message.append("\n").append(getString(R.string.dialog_incoming_hostname, host));
        if (!key.isEmpty()) {
            message.append("\n").append(getString(R.string.dialog_incoming_authkey));
        }
        message.append("\n\n").append(getString(R.string.dialog_incoming_footer));
        final String applyHost = newHost ? host : null;
        final String applyKey = key.isEmpty() ? null : key;
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.dialog_incoming_title)
                .setMessage(message.toString())
                .setCancelable(false)
                .setNegativeButton(R.string.action_ignore, null)
                .setPositiveButton(R.string.action_apply, (d, which) -> {
                    if (applyHost != null && hostInput != null) hostInput.setText(applyHost);
                    BridgeService.start(this, applyHost, applyKey);
                })
                .create();
        dialog.setOnDismissListener(d -> {
            if (pendingSetupDialog == d) pendingSetupDialog = null;
        });
        dialog.show();
        // A window drawn over the dialog must not be able to pass a tap on to it.
        if (dialog.getWindow() != null) dialog.getWindow().getDecorView().setFilterTouchesWhenObscured(true);
        for (int which : new int[] {AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE}) {
            Button b = dialog.getButton(which);
            if (b != null) b.setFilterTouchesWhenObscured(true);
        }
        pendingSetupDialog = dialog;
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (!BridgeState.get().serviceRunning) BridgeService.ensureStarted(this);
        BridgeService.refreshPowerAndDataState(this);
        BridgeService.refreshAlertNotification(this);
        ShellManager.get().setStateListener(() -> runOnUiThread(this::updateShellUi));
        ShellManager.get().refreshOnResume(this);
        maybeAutoCheckUpdate();
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ShellManager.get().setStateListener(null);
        if (topUpdateBadge != null) topUpdateBadge.clearAnimation();
        handler.removeCallbacks(refresher);
    }

    private void buildVirtualDisplayBody(LinearLayout vdCard) {
        TextView desc = text(getString(R.string.settings_vdisplay_desc), 12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        vdCard.addView(desc, topMargin(2));

        int[][] states = {{android.R.attr.state_checked}, {}};
        vdisplaySwitch = new Switch(this);
        vdisplaySwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        vdisplaySwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        vdisplaySwitch.setMinHeight(dp(48));
        vdisplaySwitch.setChecked(Prefs.virtualDisplayEnabled(this));
        vdisplaySwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setVirtualDisplayEnabled(this, on);
            if (!on && VirtualDisplayController.get().isActive()) {
                new Thread(() -> VirtualDisplayController.get().release(), "droidpod-vd-off").start();
            }
            updateShellUi();
        });
        TextView vdDesc = text(getString(R.string.settings_vdisplay_enable_desc), 12, TEXT_DIM, false);
        vdDesc.setLineSpacing(dp(2), 1f);
        vdCard.addView(settingRow(getString(R.string.settings_vdisplay_enable_title), vdDesc, vdisplaySwitch), topMargin(12));

        fastModeSwitch = new Switch(this);
        fastModeSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        fastModeSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        fastModeSwitch.setMinHeight(dp(48));
        fastModeSwitch.setChecked(Prefs.fastModeEnabled(this));
        fastModeSwitch.setOnCheckedChangeListener((v, on) -> Prefs.setFastModeEnabled(this, on));
        TextView fastDesc = text(getString(R.string.settings_fast_mode_desc), 12, TEXT_DIM, false);
        fastDesc.setLineSpacing(dp(2), 1f);
        vdCard.addView(settingRow(getString(R.string.settings_fast_mode_title), fastDesc, fastModeSwitch), topMargin(12));

        autoHealAccSwitch = new Switch(this);
        autoHealAccSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        autoHealAccSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        autoHealAccSwitch.setMinHeight(dp(48));
        autoHealAccSwitch.setChecked(Prefs.autoHealAccessibilityEnabled(this));
        autoHealAccSwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setAutoHealAccessibilityEnabled(this, on);
            if (on && PhoneAccessibilityService.instance == null) {
                ShellManager.get().tryHealAccessibilityAsync(this, true);
            }
        });
        TextView healDesc = text(getString(R.string.settings_auto_heal_acc_desc), 12, TEXT_DIM, false);
        healDesc.setLineSpacing(dp(2), 1f);
        vdCard.addView(settingRow(getString(R.string.settings_auto_heal_acc_title), healDesc, autoHealAccSwitch), topMargin(12));

        shizukuActionButton = button(getString(R.string.settings_shell_shizuku_connect), false);
        shizukuActionButton.setOnClickListener(v -> {
            ShellManager sm = ShellManager.get();
            if (sm.isHelperOutdated() && sm.getMode() == ShellManager.Mode.SHIZUKU) {
                sm.restartShizukuUserService(this);
            } else {
                sm.connectShizukuOrRequest(this);
            }
        });
        Button adbCopyButton = button(getString(R.string.settings_shell_adb_copy), false);
        adbCopyButton.setOnClickListener(v -> copyAdbHelperCommand());
        vdCard.addView(buttonRow(shizukuActionButton, adbCopyButton), topMargin(14));

        rootActionButton = button(getString(R.string.settings_shell_root_start), false);
        rootActionButton.setOnClickListener(v -> ShellManager.get().startWithRootAsync(this));
        vdCard.addView(rootActionButton, topMargin(8));
    }

    private void updateShellUi() {
        if (vdisplayBadge == null) return;
        ShellManager mgr = ShellManager.get();
        boolean ready = mgr.isReady();
        boolean outdated = mgr.isHelperOutdated();
        boolean vdOn = Prefs.virtualDisplayEnabled(this);
        String badgeText;
        int badgeColor;
        if (ready && outdated) {
            badgeText = getString(R.string.settings_vdisplay_badge_outdated, mgr.getMode().wireName);
            badgeColor = AMBER_TEXT;
        } else if (ready) {
            badgeText = getString(R.string.settings_vdisplay_badge_ready, mgr.getMode().wireName);
            badgeColor = GREEN_TEXT;
        } else {
            badgeText = getString(R.string.settings_vdisplay_badge_off);
            badgeColor = AMBER_TEXT;
        }
        setText(vdisplayBadge, badgeText);
        vdisplayBadge.setTextColor(badgeColor);

        String line1 = ready
                ? (outdated
                    ? getString(R.string.dash_companion_outdated)
                    : getString(R.string.dash_companion_ready, mgr.getMode().wireName))
                : getString(R.string.dash_companion_off);
        String line2 = getString(vdOn ? R.string.dash_display_virtual : R.string.dash_display_main);
        if (tileCompanion != null) {
            int dotCol = (ready && !outdated) ? GREEN : AMBER;
            int bdgRes = !ready ? R.string.dash_badge_off
                    : (outdated ? R.string.dash_badge_rebind : R.string.dash_badge_ready);
            int bdgCol = (ready && !outdated) ? GREEN_TEXT : AMBER_TEXT;
            tileCompanion.update(dotCol, getString(bdgRes), bdgCol,
                    line1, line2, (!ready && vdOn) || outdated);
        }
        SettingAccordion displayAcc = accordions.get(SEC_DISPLAY);
        if (displayAcc != null) {
            displayAcc.setSummary(line1 + " · " + line2);
        }
        if (vdisplaySwitch != null && vdisplaySwitch.isChecked() != vdOn) {
            vdisplaySwitch.setChecked(vdOn);
        }
        boolean fastOn = Prefs.fastModeEnabled(this);
        if (fastModeSwitch != null && fastModeSwitch.isChecked() != fastOn) {
            fastModeSwitch.setChecked(fastOn);
        }
        boolean healOn = Prefs.autoHealAccessibilityEnabled(this);
        if (autoHealAccSwitch != null && autoHealAccSwitch.isChecked() != healOn) {
            autoHealAccSwitch.setChecked(healOn);
        }
        if (shizukuActionButton != null) {
            boolean shizukuReady = ready && mgr.getMode() == ShellManager.Mode.SHIZUKU;
            if (shizukuReady && outdated) {
                shizukuActionButton.setText(getString(R.string.settings_shell_shizuku_rebind));
                setEnabled(shizukuActionButton, true);
            } else if (shizukuReady) {
                shizukuActionButton.setText(getString(R.string.settings_shell_shizuku_connected));
                setEnabled(shizukuActionButton, false);
            } else if (!mgr.isShizukuRunning()) {
                shizukuActionButton.setText(getString(R.string.settings_shell_shizuku_open));
                setEnabled(shizukuActionButton, mgr.isShizukuInstalled(this));
            } else {
                shizukuActionButton.setText(getString(R.string.settings_shell_shizuku_connect));
                setEnabled(shizukuActionButton, true);
            }
        }
        updateCallUi();
        if (rootActionButton != null) {
            rootActionButton.setVisibility(ShellManager.isSuAvailable() && !ready ? View.VISIBLE : View.GONE);
        }
    }

    private void copyAdbHelperCommand() {
        String cmd = ShellManager.get().adbLaunchCommand(this);
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(ClipData.newPlainText("AgentHand ADB Helper", cmd));
            Toast.makeText(this, getString(R.string.toast_adb_command_copied), Toast.LENGTH_SHORT).show();
        }
    }

    // ---- View helpers -----------------------------------------------------

    /** Progressive setup row: aligned vertical rail across completed rows and active card. */
    private final class SetupStep {
        final LinearLayout view;
        final TextView icon;
        final TextView titleView;
        final TextView desc;
        final LinearLayout progressBox;
        final LinearLayout subDoneRow;
        final TextView subDoneText;
        final LinearLayout subWaitRow;
        final TextView subWaitText;
        final Button action;
        private Runnable onAction;
        private int shownState = -1;
        private boolean shownExpanded = false;

        SetupStep(int index, String title, Runnable onHeaderTap) {
            view = new LinearLayout(MainActivity.this);
            view.setOrientation(LinearLayout.VERTICAL);

            LinearLayout header = new LinearLayout(MainActivity.this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setMinimumHeight(dp(36));

            icon = new TextView(MainActivity.this);
            icon.setGravity(Gravity.CENTER);
            icon.setTextSize(11);
            icon.setTypeface(Typeface.DEFAULT_BOLD);
            icon.setIncludeFontPadding(false);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(dp(22), dp(22));
            ilp.rightMargin = dp(12);
            header.addView(icon, ilp);

            titleView = text(index + ". " + title, 14, TEXT, true);
            header.addView(titleView, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            view.addView(header);

            desc = text("", 13, TEXT_DIM, false);
            desc.setLineSpacing(dp(2), 1f);
            LinearLayout.LayoutParams dlp = topMargin(8);
            dlp.leftMargin = dp(34);
            view.addView(desc, dlp);

            // Multi-stage progress block (used while connecting / issuing ACME TLS certificate).
            progressBox = new LinearLayout(MainActivity.this);
            progressBox.setOrientation(LinearLayout.VERTICAL);
            LinearLayout.LayoutParams plp = topMargin(10);
            plp.leftMargin = dp(34);
            view.addView(progressBox, plp);

            subDoneRow = new LinearLayout(MainActivity.this);
            subDoneRow.setOrientation(LinearLayout.HORIZONTAL);
            subDoneRow.setGravity(Gravity.CENTER_VERTICAL);
            TextView check = new TextView(MainActivity.this);
            check.setText("✓");
            check.setTextSize(12);
            check.setTextColor(GREEN_TEXT);
            check.setTypeface(Typeface.DEFAULT_BOLD);
            LinearLayout.LayoutParams clp = wrap();
            clp.rightMargin = dp(8);
            subDoneRow.addView(check, clp);
            subDoneText = text("", 13, TEXT, true);
            subDoneRow.addView(subDoneText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            progressBox.addView(subDoneRow);

            subWaitRow = new LinearLayout(MainActivity.this);
            subWaitRow.setOrientation(LinearLayout.HORIZONTAL);
            subWaitRow.setGravity(Gravity.CENTER_VERTICAL);
            ProgressBar spin = makeSpinner(GREEN_TEXT);
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(dp(15), dp(15));
            slp.rightMargin = dp(8);
            subWaitRow.addView(spin, slp);
            subWaitText = text("", 13, TEXT_DIM, false);
            subWaitText.setLineSpacing(dp(2), 1f);
            subWaitRow.addView(subWaitText, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            progressBox.addView(subWaitRow, topMargin(6));

            action = button("", true);
            action.setMinWidth(dp(180));
            action.setMinimumWidth(dp(180));
            action.setPadding(dp(20), 0, dp(20), 0);
            action.setOnClickListener(v -> {
                if (onAction != null) onAction.run();
            });
            LinearLayout.LayoutParams alp = topMargin(12, true);
            alp.leftMargin = dp(34);
            view.addView(action, alp);

            if (onHeaderTap != null) {
                header.setOnClickListener(v -> onHeaderTap.run());
            }
        }

        void setTitle(String title) {
            setText(titleView, title);
        }

        void set(int state, boolean expanded, String description, String actionLabel, boolean primary,
                 Runnable run, String subDone, String subProgress) {
            boolean showDetail = expanded && state != DONE;
            if (state != shownState || showDetail != shownExpanded) {
                shownState = state;
                shownExpanded = showDetail;

                GradientDrawable cardBg = new GradientDrawable();
                cardBg.setCornerRadius(dp(12));
                if (showDetail) {
                    cardBg.setColor(SURFACE);
                    cardBg.setStroke(dp(1), state == TODO ? BUTTON_STROKE : STROKE);
                    view.setPadding(dp(16), dp(14), dp(16), dp(16));
                } else {
                    cardBg.setColor(Color.TRANSPARENT);
                    // Keep the exact same horizontal inset as active cards so all 5 icons share one vertical axis.
                    view.setPadding(dp(16), dp(6), dp(16), dp(6));
                }
                view.setBackground(cardBg);

                GradientDrawable ibg = new GradientDrawable();
                ibg.setShape(GradientDrawable.OVAL);
                if (state == DONE) {
                    ibg.setColor(GREEN_PRIMARY);
                    icon.setText("✓");
                    icon.setTextColor(Color.WHITE);
                    titleView.setTextColor(TEXT_DIM);
                } else if (showDetail) {
                    ibg.setColor(Color.TRANSPARENT);
                    ibg.setStroke(dp(2), state == TODO ? GREEN : GREEN_TEXT);
                    icon.setText("");
                    titleView.setTextColor(TEXT);
                } else {
                    ibg.setColor(Color.TRANSPARENT);
                    ibg.setStroke(dp(1.5f), 0xFF484F58);
                    icon.setText("");
                    titleView.setTextColor(TEXT_DIM);
                }
                icon.setBackground(ibg);
            }

            boolean showDesc = showDetail && description != null;
            desc.setVisibility(showDesc ? View.VISIBLE : View.GONE);
            if (showDesc) setText(desc, description);

            boolean showProgress = showDetail && (subDone != null || subProgress != null);
            progressBox.setVisibility(showProgress ? View.VISIBLE : View.GONE);
            if (showProgress) {
                boolean hasDone = subDone != null;
                subDoneRow.setVisibility(hasDone ? View.VISIBLE : View.GONE);
                if (hasDone) setText(subDoneText, subDone);
                boolean hasWait = subProgress != null;
                subWaitRow.setVisibility(hasWait ? View.VISIBLE : View.GONE);
                if (hasWait) {
                    setText(subWaitText, subProgress);
                    ((LinearLayout.LayoutParams) subWaitRow.getLayoutParams()).topMargin = hasDone ? dp(6) : 0;
                }
            }

            boolean showAction = showDetail && state == TODO && actionLabel != null;
            action.setVisibility(showAction ? View.VISIBLE : View.GONE);
            if (showAction) {
                setText(action, actionLabel);
                styleButton(action, primary);
            }
            onAction = run;
        }
    }

    private ProgressBar makeSpinner(int tintColor) {
        ProgressBar pb = new ProgressBar(this, null, android.R.attr.progressBarStyleSmall);
        pb.setIndeterminate(true);
        pb.setIndeterminateTintList(ColorStateList.valueOf(tintColor));
        return pb;
    }

    private void styleBanner(int fill, int stroke) {
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(fill);
        bg.setStroke(dp(1), stroke);
        statusBanner.setBackground(bg);
    }

    private void showStatusIndicator(boolean spinning, int color) {
        statusSpinner.setVisibility(spinning ? View.VISIBLE : View.GONE);
        statusDot.setVisibility(spinning ? View.GONE : View.VISIBLE);
        if (spinning) {
            statusSpinner.setIndeterminateTintList(ColorStateList.valueOf(color));
        } else {
            GradientDrawable bg = new GradientDrawable();
            bg.setShape(GradientDrawable.OVAL);
            bg.setColor(color);
            statusDot.setBackground(bg);
        }
    }

    private void styleSegTab(TextView tab, boolean active) {
        Object cur = tab.getTag();
        if (cur != null && (Boolean) cur == active) return;
        tab.setTag(active);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(7));
        bg.setColor(active ? 0xFF2D333B : Color.TRANSPARENT);
        tab.setBackground(bg);
        tab.setTextColor(active ? Color.WHITE : TEXT_DIM);
    }

    private TextView modeSegment(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setGravity(Gravity.CENTER);
        t.setMinHeight(dp(44));
        t.setPadding(dp(10), dp(10), dp(10), dp(10));
        return t;
    }

    private void styleModeSegment(TextView seg, boolean active) {
        Object cur = seg.getTag();
        if (cur != null && (Boolean) cur == active) return;
        seg.setTag(active);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(7));
        bg.setColor(active ? GREEN_PRIMARY : Color.TRANSPARENT);
        seg.setBackground(bg);
        seg.setTextColor(active ? Color.WHITE : TEXT_DIM);
    }

    private TextView inlineAction(String label, int color, boolean trailing) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextSize(13);
        t.setTextColor(color);
        t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        t.setMinHeight(dp(44));
        t.setGravity(Gravity.CENTER);
        // Align the trailing inline link flush with the card's right edge (matching Pause / Revoke All / Switch).
        t.setPadding(dp(10), dp(8), trailing ? dp(2) : dp(10), dp(8));
        return t;
    }

    private View settingRow(String title, TextView detail, View control) {
        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.addView(text(title, 14, TEXT, true));
        if (detail != null) {
            col.addView(detail, topMargin(2));
        }

        LinearLayout row = new LinearLayout(this);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams clp = wrap();
        clp.leftMargin = dp(12);
        row.addView(control, clp);
        return row;
    }

    private void addDivider(LinearLayout card, int topDp) {
        View divider = new View(this);
        divider.setBackgroundColor(STROKE);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.topMargin = dp(topDp);
        card.addView(divider, lp);
    }

    private LinearLayout card() {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(18), dp(18), dp(18), dp(18));
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(14));
        bg.setColor(SURFACE);
        bg.setStroke(dp(1), STROKE);
        card.setBackground(bg);
        return card;
    }

    private EditText field(String value, String hint, int inputType) {
        EditText e = new EditText(this);
        e.setSingleLine(true);
        e.setInputType(inputType);
        e.setText(value);
        e.setHint(hint);
        e.setHintTextColor(HINT);
        e.setTextColor(TEXT);
        e.setTextSize(14);
        e.setTypeface(Typeface.MONOSPACE);
        e.setImeOptions(EditorInfo.IME_ACTION_DONE);
        e.setPadding(dp(12), 0, dp(12), 0);
        e.setMinHeight(dp(48));
        e.setMinimumHeight(dp(48));
        if (Build.VERSION.SDK_INT >= 26) e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        e.setOnFocusChangeListener((v, focused) -> {
            if (focused) revealFocusedField();
        });
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(8));
        bg.setColor(BG);
        bg.setStroke(dp(1), BUTTON_STROKE);
        e.setBackground(bg);
        return e;
    }

    private void revealFocusedField() {
        if (keyboardHeight <= 0) return;
        scroll.post(() -> {
            View focused = getCurrentFocus();
            if (!(focused instanceof EditText) || keyboardHeight <= 0) return;
            Rect r = new Rect(0, 0, focused.getWidth(), focused.getHeight());
            scroll.offsetDescendantRectToMyCoords(focused, r);
            int top = scroll.getScrollY() + scroll.getPaddingTop() + dp(36);
            int bottom = scroll.getScrollY() + scroll.getHeight() - keyboardHeight - dp(16);
            if (r.bottom > bottom) {
                scroll.smoothScrollBy(0, r.bottom - bottom);
            } else if (r.top < top) {
                scroll.smoothScrollBy(0, r.top - top);
            }
        });
    }

    private LinearLayout.LayoutParams fieldParams() {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(48));
        lp.topMargin = dp(6);
        return lp;
    }

    private TextView text(String value, int sp, int color, boolean medium) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (medium) t.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        return t;
    }

    private Button button(String label, boolean primary) {
        Button b = new Button(this);
        b.setText(label);
        b.setAllCaps(false);
        b.setTextSize(13);
        b.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(dp(44));
        b.setMinimumHeight(dp(44));
        b.setPadding(dp(14), 0, dp(14), 0);
        b.setStateListAnimator(null);
        styleButton(b, primary);
        return b;
    }

    private Button dangerButton(String label) {
        Button b = button(label, false);
        b.setTextColor(RED);
        b.setTag(null);
        return b;
    }

    private void styleButton(Button b, boolean primary) {
        Object current = b.getTag();
        if (current != null && (Boolean) current == primary) return;
        b.setTag(primary);
        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(dp(9));
        bg.setColor(primary ? GREEN_PRIMARY : BUTTON);
        if (!primary) bg.setStroke(dp(1), BUTTON_STROKE);
        GradientDrawable mask = new GradientDrawable();
        mask.setCornerRadius(dp(9));
        mask.setColor(Color.WHITE);
        b.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), bg, mask));
        b.setTextColor(primary ? Color.WHITE : TEXT);
    }

    private LinearLayout buttonRow(Button first, Button second) {
        LinearLayout row = new LinearLayout(this);
        row.addView(first, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(8);
        row.addView(second, lp);
        return row;
    }

    private static void setText(TextView view, String value) {
        if (!value.contentEquals(view.getText())) view.setText(value);
    }

    private static void setEnabled(View v, boolean enabled) {
        v.setEnabled(enabled);
        v.setAlpha(enabled ? 1f : 0.4f);
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | (alpha << 24);
    }

    private LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private LinearLayout.LayoutParams topMargin(int dps) {
        return topMargin(dps, false);
    }

    private LinearLayout.LayoutParams topMargin(int dps, boolean wrapWidth) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                wrapWidth ? ViewGroup.LayoutParams.WRAP_CONTENT : ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dps);
        return lp;
    }

    private LinearLayout tileRow(View left, View right) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams lp1 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp1.rightMargin = dp(5);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp2.leftMargin = dp(5);
        row.addView(left, lp1);
        row.addView(right, lp2);
        return row;
    }

    private TextView settingsGroupHeader(String label) {
        TextView tv = text(label, 12, TEXT_DIM, true);
        tv.setPadding(dp(4), 0, dp(4), 0);
        return tv;
    }

    private SettingAccordion addAccordion(String key, String title) {
        SettingAccordion acc = new SettingAccordion(key, title);
        accordions.put(key, acc);
        return acc;
    }

    /** 主页 2×2 仪表板状态卡片，点击直达对应设置项。 */
    private final class DashboardTile {
        final LinearLayout box;
        final View dot;
        final TextView badge;
        final TextView line1;
        final TextView line2;

        DashboardTile(String title, Runnable onClick) {
            box = new LinearLayout(MainActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(13), dp(12), dp(13), dp(12));
            applyBoxStyle(false);
            box.setOnClickListener(v -> onClick.run());

            LinearLayout head = new LinearLayout(MainActivity.this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            dot = new View(MainActivity.this);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(8), dp(8));
            dlp.rightMargin = dp(6);
            head.addView(dot, dlp);

            TextView titleTv = text(title, 12, TEXT, true);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            head.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            badge = text("", 11, TEXT_DIM, true);
            badge.setSingleLine(true);
            LinearLayout.LayoutParams blp = wrap();
            blp.leftMargin = dp(6);
            head.addView(badge, blp);
            box.addView(head);

            line1 = text("", 12, TEXT, false);
            line1.setSingleLine(true);
            line1.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(line1, topMargin(8));

            line2 = text("", 11, TEXT_DIM, false);
            line2.setSingleLine(true);
            line2.setEllipsize(TextUtils.TruncateAt.END);
            box.addView(line2, topMargin(2));
        }

        private void applyBoxStyle(boolean warn) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(14));
            bg.setColor(warn ? AMBER_SURFACE : SURFACE);
            bg.setStroke(dp(1), warn ? AMBER_STROKE : STROKE);
            box.setBackground(bg);
        }

        void update(int dotColor, String badgeText, int badgeColor, String l1, String l2, boolean warn) {
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(dotColor);
            dot.setBackground(d);
            setText(badge, badgeText);
            badge.setTextColor(badgeColor);
            setText(line1, l1);
            setText(line2, l2);
            applyBoxStyle(warn);
        }
    }

    /** 设置页手风琴折叠卡片：收起时只显示标题、一句话摘要和状态标签，点击展开配置表单。 */
    private final class SettingAccordion {
        final LinearLayout card;
        final TextView summary;
        final TextView badge;
        final TextView arrow;
        final View divider;
        final LinearLayout body;

        SettingAccordion(String key, String title) {
            card = card();
            card.setPadding(dp(16), dp(14), dp(16), dp(14));

            LinearLayout header = new LinearLayout(MainActivity.this);
            header.setOrientation(LinearLayout.HORIZONTAL);
            header.setGravity(Gravity.CENTER_VERTICAL);
            header.setMinimumHeight(dp(42));
            header.setOnClickListener(v -> toggleSettingsSection(key));

            LinearLayout col = new LinearLayout(MainActivity.this);
            col.setOrientation(LinearLayout.VERTICAL);
            TextView titleTv = text(title, 15, TEXT, true);
            col.addView(titleTv);
            summary = text("", 12, TEXT_DIM, false);
            summary.setSingleLine(true);
            summary.setEllipsize(TextUtils.TruncateAt.END);
            col.addView(summary, topMargin(2));
            header.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            badge = text("", 11, TEXT_DIM, true);
            badge.setSingleLine(true);
            LinearLayout.LayoutParams blp = wrap();
            blp.leftMargin = dp(8);
            header.addView(badge, blp);

            arrow = text("▸", 14, TEXT_DIM, true);
            LinearLayout.LayoutParams alp = wrap();
            alp.leftMargin = dp(10);
            header.addView(arrow, alp);
            card.addView(header);

            divider = new View(MainActivity.this);
            divider.setBackgroundColor(STROKE);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            dlp.topMargin = dp(12);
            divider.setVisibility(View.GONE);
            card.addView(divider, dlp);

            body = new LinearLayout(MainActivity.this);
            body.setOrientation(LinearLayout.VERTICAL);
            body.setPadding(0, dp(12), 0, 0);
            body.setVisibility(View.GONE);
            card.addView(body);
        }

        void setSummary(String text) {
            setText(summary, text);
            summary.setVisibility(text == null || text.isEmpty() ? View.GONE : View.VISIBLE);
        }

        void setBadge(String text, int color) {
            setText(badge, text);
            badge.setTextColor(color);
        }

        void setExpanded(boolean expanded) {
            int vis = expanded ? View.VISIBLE : View.GONE;
            if (body.getVisibility() != vis) {
                divider.setVisibility(vis);
                body.setVisibility(vis);
            }
            setText(arrow, expanded ? "▾" : "▸");
        }
    }

    /** AI 电话展开区的 2×2 紧凑绿色状态小卡片（就绪绿灯+绿底，未就绪琥珀警示，点击可修复）。 */
    private final class CallStatusTile {
        final LinearLayout box;
        final View dot;
        final TextView stateTv;

        CallStatusTile(String title, Runnable onClick) {
            box = new LinearLayout(MainActivity.this);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(dp(12), dp(10), dp(12), dp(10));
            box.setOnClickListener(v -> onClick.run());

            LinearLayout head = new LinearLayout(MainActivity.this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            dot = new View(MainActivity.this);
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(dp(8), dp(8));
            dlp.rightMargin = dp(6);
            head.addView(dot, dlp);

            TextView titleTv = text(title, 12, TEXT, true);
            titleTv.setSingleLine(true);
            titleTv.setEllipsize(TextUtils.TruncateAt.END);
            head.addView(titleTv, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            box.addView(head);

            stateTv = text("", 12, TEXT_DIM, true);
            stateTv.setSingleLine(true);
            box.addView(stateTv, topMargin(6));
            update(false, "");
        }

        void update(boolean ok, String label) {
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(dp(12));
            bg.setColor(ok ? GREEN_SURFACE : AMBER_SURFACE);
            bg.setStroke(dp(1), ok ? GREEN_STROKE : AMBER_STROKE);
            box.setBackground(bg);

            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(ok ? GREEN : AMBER);
            dot.setBackground(d);

            setText(stateTv, label);
            stateTv.setTextColor(ok ? GREEN_TEXT : AMBER_TEXT);
        }
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
