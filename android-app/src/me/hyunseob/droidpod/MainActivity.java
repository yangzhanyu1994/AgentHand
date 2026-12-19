package me.hyunseob.droidpod;

import static me.hyunseob.droidpod.MainUi.DONE;
import static me.hyunseob.droidpod.MainUi.TAB_HOME;
import static me.hyunseob.droidpod.MainUi.TAB_SETTINGS;
import static me.hyunseob.droidpod.MainUi.TODO;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.NotificationManager;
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
import me.hyunseob.droidpod.calls.CallManager;
import me.hyunseob.droidpod.calls.CallPolicy;
import me.hyunseob.droidpod.calls.CallSettings;
import me.hyunseob.droidpod.calls.PhoneContacts;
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
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import me.hyunseob.droidpod.display.VirtualDisplayController;
import me.hyunseob.droidpod.shell.ShellManager;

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
    private TextView callStatusText;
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
        bar.addView(title, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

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
        warningActionBtn.setOnClickListener(v -> {
            checksExpanded = true;
            selectTab(TAB_SETTINGS);
        });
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

        // 3) Connect Card (Pairing Code + MCP URL)
        LinearLayout connectCard = card();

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
        connectCard.addView(codeHeader);

        codeText = text("", 32, TEXT, false);
        codeText.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
        codeText.setLetterSpacing(0.06f);
        // Keeps the code out of accessibility trees that skip unimportant views;
        // PhoneAccessibilityService.ownSafe also redacts it as a second layer.
        codeText.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        connectCard.addView(codeText, topMargin(2));

        TextView codeHint = text(getString(R.string.pairing_code_hint),
                12, TEXT_DIM, false);
        codeHint.setLineSpacing(dp(2), 1f);
        connectCard.addView(codeHint, topMargin(6));

        // Shown only while wrong codes have locked pairing. Anyone who can
        // reach the consent page can cause the lock; only this button lifts it.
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
        connectCard.addView(pairingLockBox, topMargin(6));

        addDivider(connectCard, 16);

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
        connectCard.addView(urlHeader, topMargin(10));

        connectionNames = text("", 15, TEXT, false);
        connectionNames.setTypeface(Typeface.MONOSPACE);
        connectionNames.setLineSpacing(dp(4), 1f);
        connectCard.addView(connectionNames, topMargin(6));

        urlText = text("", 13, TEXT, false);
        urlText.setTypeface(Typeface.MONOSPACE);
        urlText.setTextIsSelectable(true);
        urlText.setLineSpacing(dp(2), 1f);
        connectCard.addView(urlText, topMargin(2));

        agentGuide = new LinearLayout(this);
        agentGuide.setOrientation(LinearLayout.VERTICAL);
        addDivider(agentGuide, 16);
        agentHint = text("", 13, TEXT_DIM, false);
        agentHint.setLineSpacing(dp(2), 1f);
        agentGuide.addView(agentHint, topMargin(12));
        firstPromptButton = button(getString(R.string.action_copy_first_prompt), true);
        setupPromptButton = button(getString(R.string.action_copy_setup_prompt), false);
        agentGuide.addView(firstPromptButton, topMargin(10));
        agentGuide.addView(setupPromptButton, topMargin(10));
        connectCard.addView(agentGuide);
        container.addView(connectCard, topMargin(14));

        // 4) Access & Protection Card
        LinearLayout accessCard = card();
        accessCard.addView(text(getString(R.string.access_card_title), 16, TEXT, true));

        clientsText = text("", 13, TEXT_DIM, false);
        clientsText.setLineSpacing(dp(2), 1f);
        revokeButton = dangerButton(getString(R.string.action_revoke_all));
        revokeButton.setOnClickListener(v -> confirmRevokeAll());
        accessCard.addView(settingRow(getString(R.string.clients_label), clientsText, revokeButton), topMargin(14));

        clientsListBox = new LinearLayout(this);
        clientsListBox.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable clBg = new GradientDrawable();
        clBg.setCornerRadius(dp(10));
        clBg.setColor(BG);
        clBg.setStroke(dp(1), STROKE);
        clientsListBox.setBackground(clBg);
        clientsListBox.setVisibility(View.GONE);
        accessCard.addView(clientsListBox, topMargin(12));

        addDivider(accessCard, 14);

        TextView guardDesc = text(getString(R.string.guard_desc),
                12, TEXT_DIM, false);
        guardDesc.setLineSpacing(dp(2), 1f);
        guardSwitch = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        guardSwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        guardSwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        guardSwitch.setMinHeight(dp(48));
        guardSwitch.setChecked(Prefs.sensitiveGuardEnabled(this));
        guardSwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setSensitiveGuard(this, on);
            Toast.makeText(this, on ? R.string.toast_guard_on : R.string.toast_guard_off, Toast.LENGTH_SHORT).show();
        });
        guardSwitch.setContentDescription(getString(R.string.guard_title));
        accessCard.addView(settingRow(getString(R.string.guard_title), guardDesc, guardSwitch), topMargin(14));

        addDivider(accessCard, 14);

        TextView overlayDesc = text(getString(R.string.overlay_desc),
                12, TEXT_DIM, false);
        overlayDesc.setLineSpacing(dp(2), 1f);
        overlaySwitch = new Switch(this);
        overlaySwitch.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        overlaySwitch.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        overlaySwitch.setMinHeight(dp(48));
        overlaySwitch.setChecked(Prefs.showOverlayEnabled(this));
        overlaySwitch.setOnCheckedChangeListener((v, on) -> {
            Prefs.setShowOverlay(this, on);
            Toast.makeText(this, on ? R.string.toast_overlay_on : R.string.toast_overlay_off, Toast.LENGTH_SHORT).show();
        });
        overlaySwitch.setContentDescription(getString(R.string.overlay_title));
        accessCard.addView(settingRow(getString(R.string.overlay_title), overlayDesc, overlaySwitch), topMargin(14));

        addDivider(accessCard, 14);

        activityText = text("", 12, TEXT_DIM, false);
        activityText.setLineSpacing(dp(2), 1f);
        activityText.setId(R.id.activity_log);
        TextView viewActivity = inlineAction(getString(R.string.action_view), BLUE, true);
        viewActivity.setOnClickListener(v -> showActivity());
        accessCard.addView(settingRow(getString(R.string.activity_title), activityText, viewActivity), topMargin(14));

        container.addView(accessCard, topMargin(14));
        return container;
    }

    // ---- Settings View ---------------------------------------------------

    private LinearLayout buildSettingsView() {
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.VERTICAL);

        // 1) Network & Hostname Card
        LinearLayout netCard = card();
        netCard.addView(text(getString(R.string.settings_network_title), 16, TEXT, true));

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
        netCard.addView(modeRow, topMargin(12));

        TextView modeHint = text(getString(R.string.settings_network_mode_hint), 12, TEXT_DIM, false);
        modeHint.setLineSpacing(dp(2), 1f);
        netCard.addView(modeHint, topMargin(8));

        addDivider(netCard, 16);
        netCard.addView(text(getString(R.string.settings_hostname_label), 13, TEXT_DIM, true), topMargin(14));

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
        netCard.addView(hostRow, topMargin(8));

        addDivider(netCard, 16);
        TextView resetDesc = text(getString(R.string.settings_reset_tailscale_desc), 12, TEXT_DIM, false);
        resetDesc.setLineSpacing(dp(2), 1f);
        Button resetTailscale = dangerButton(getString(R.string.action_reset));
        resetTailscale.setOnClickListener(v -> confirmResetTailscale());
        netCard.addView(settingRow(getString(R.string.settings_reset_tailscale_title), resetDesc, resetTailscale),
                topMargin(14));
        container.addView(netCard);

        LinearLayout displayCard = card();
        String keepTitle = getString(R.string.keep_screen_on_title);
        TextView keepDesc = text(getString(R.string.keep_screen_on_detail), 12, TEXT_DIM, false);
        keepDesc.setLineSpacing(dp(2), 1f);
        Switch keepScreen = new Switch(this);
        int[][] states = {{android.R.attr.state_checked}, {}};
        keepScreen.setThumbTintList(new ColorStateList(states, new int[] {GREEN, GRAY}));
        keepScreen.setTrackTintList(new ColorStateList(states, new int[] {withAlpha(GREEN, 0x66), BUTTON_STROKE}));
        keepScreen.setMinHeight(dp(48));
        keepScreen.setContentDescription(keepTitle);
        keepScreen.setChecked(Prefs.keepScreenOn(this));
        keepScreen.setOnCheckedChangeListener((v, on) -> Prefs.setKeepScreenOn(this, on));
        displayCard.addView(settingRow(keepTitle, keepDesc, keepScreen));
        container.addView(displayCard, topMargin(14));

        // 1.5) Background Virtual Display & Speed Card
        container.addView(buildVirtualDisplayCard(), topMargin(14));

        // 2) Notification Webhook Card
        LinearLayout hookCard = card();
        LinearLayout hookHeader = new LinearLayout(this);
        hookHeader.setGravity(Gravity.CENTER_VERTICAL);
        hookHeader.addView(text(getString(R.string.settings_webhook_title), 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        webhookBadge = text("", 12, TEXT_DIM, true);
        hookHeader.addView(webhookBadge, wrap());
        hookCard.addView(hookHeader);

        TextView hookDesc = text(getString(R.string.settings_webhook_desc),
                12, TEXT_DIM, false);
        hookDesc.setLineSpacing(dp(2), 1f);
        hookCard.addView(hookDesc, topMargin(4));

        hookCard.addView(text(getString(R.string.settings_webhook_url_label), 13, TEXT_DIM, true), topMargin(14));
        // Visible-password keeps the URL readable here while PhoneAccessibilityService
        // treats it as a password field and never reads it back to remote clients.
        webhookUrlInput = field(Prefs.webhookUrl(this), getString(R.string.settings_webhook_url_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookCard.addView(webhookUrlInput, fieldParams());

        hookCard.addView(text(getString(R.string.settings_webhook_secret_label), 13, TEXT_DIM, true), topMargin(12));
        webhookSecretInput = field(Prefs.webhookSecret(this), getString(R.string.settings_webhook_secret_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        hookCard.addView(webhookSecretInput, fieldParams());

        hookCard.addView(text(getString(R.string.settings_webhook_packages_label), 13, TEXT_DIM, true), topMargin(12));
        webhookPackagesInput = field(Prefs.webhookPackages(this), getString(R.string.settings_webhook_packages_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI
                        | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        hookCard.addView(webhookPackagesInput, fieldParams());
        hookCard.addView(text(getString(R.string.settings_webhook_packages_desc), 12, TEXT_DIM, false),
                topMargin(6));

        Button saveHook = button(getString(R.string.action_save), false);
        saveHook.setOnClickListener(v -> saveWebhook(true));
        webhookTestButton = button(getString(R.string.action_send_test), false);
        webhookTestButton.setOnClickListener(v -> sendTestWebhook());
        hookCard.addView(buttonRow(saveHook, webhookTestButton), topMargin(14));

        webhookStatus = text("", 12, TEXT_DIM, false);
        webhookStatus.setLineSpacing(dp(2), 1f);
        hookCard.addView(webhookStatus, topMargin(10));
        container.addView(hookCard, topMargin(14));

        container.addView(buildCallSettingsCard(), topMargin(14));

        container.addView(buildScriptsCard(), topMargin(14));

        // 3) System Checks Card (collapsible)
        LinearLayout checksCard = card();
        LinearLayout checksHeader = new LinearLayout(this);
        checksHeader.setGravity(Gravity.CENTER_VERTICAL);
        checksHeader.setMinimumHeight(dp(44));
        checksHeader.addView(text(getString(R.string.settings_checks_title), 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        checksSummaryText = text("", 13, GREEN_TEXT, true);
        checksHeader.addView(checksSummaryText, wrap());
        checksHeader.setOnClickListener(v -> {
            checksExpanded = !checksExpanded;
            updateUi();
        });
        checksCard.addView(checksHeader);

        checksListBox = new LinearLayout(this);
        checksListBox.setOrientation(LinearLayout.VERTICAL);

        settingsRestrictedBox = buildRestrictedHint();
        checksListBox.addView(settingsRestrictedBox, topMargin(12));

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
        checksCard.addView(checksListBox);
        container.addView(checksCard, topMargin(14));

        // 4) Version & security footer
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

        // Home Connect & Access cards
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

        setText(clientsText, ui.clientsText);
        setEnabled(revokeButton, ui.canRevoke);
        renderClientsList(ui.clientList);
        setText(activityText, ui.st.activityLastAt <= 0L ? getString(R.string.activity_desc)
                : getString(R.string.activity_last, formatDateTime(ui.st.activityLastAt), ui.st.activityLastClient));
        if (guardSwitch.isChecked() != ui.guardOn) {
            guardSwitch.setChecked(ui.guardOn);
        }
        if (overlaySwitch.isChecked() != ui.overlayOn) {
            overlaySwitch.setChecked(ui.overlayOn);
        }

        // ---- Settings views
        styleModeSegment(modeFunnelSeg, !ui.tailnetOnly);
        styleModeSegment(modeTailnetSeg, ui.tailnetOnly);

        setText(webhookBadge, ui.webhookBadge);
        webhookBadge.setTextColor(textOf(ui.webhookBadgeTone));
        setText(webhookStatus, ui.webhookLine);
        webhookStatus.setTextColor(textOf(ui.webhookLineTone));
        setEnabled(webhookTestButton, ui.webhookTestEnabled);

        checksListBox.setVisibility(ui.showChecks ? View.VISIBLE : View.GONE);
        setText(checksSummaryText, ui.checksSummary);
        checksSummaryText.setTextColor(textOf(ui.checksTone));
        settingsRestrictedBox.setVisibility(ui.needRestricted ? View.VISIBLE : View.GONE);
        updateShellUi();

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
                return () -> {
                    if (activeTab == TAB_SETTINGS) {
                        scroll.scrollTo(0, 0);
                    } else {
                        selectTab(TAB_SETTINGS);
                    }
                };
            case SHOW_CHECKS:
                return () -> {
                    checksExpanded = true;
                    selectTab(TAB_SETTINGS);
                };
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

    private LinearLayout buildCallSettingsCard() {
        CallSettings call = new CallSettings(this);
        LinearLayout card = card();
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(text(getString(R.string.settings_call_title), 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        callBadge = text("", 12, TEXT_DIM, true);
        header.addView(callBadge, wrap());
        card.addView(header);

        TextView callDesc = text(getString(R.string.settings_call_desc), 12, TEXT_DIM, false);
        callDesc.setLineSpacing(dp(2), 1f);
        card.addView(callDesc, topMargin(4));

        callStatusText = text("", 12, TEXT_DIM, false);
        callStatusText.setLineSpacing(dp(3), 1f);
        callStatusText.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable callStatusBg = new GradientDrawable();
        callStatusBg.setColor(0xFF14181E);
        callStatusBg.setStroke(dp(1), 0xFF2B313A);
        callStatusBg.setCornerRadius(dp(10));
        callStatusText.setBackground(callStatusBg);
        card.addView(callStatusText, topMargin(10));

        Switch callEnabled = new Switch(this);
        callEnabled.setChecked(call.enabled());
        card.addView(settingRow(getString(R.string.settings_call_enabled),
                text(getString(R.string.settings_call_enabled_desc), 12, TEXT_DIM, false), callEnabled));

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

        EditText greet = field(call.greeting(), getString(R.string.settings_call_greeting_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        card.addView(text(getString(R.string.settings_call_greeting_label), 13, TEXT_DIM, true), topMargin(12));
        card.addView(greet, fieldParams());

        EditText persona = field(call.persona(), getString(R.string.settings_call_persona_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        card.addView(text(getString(R.string.settings_call_persona_label), 13, TEXT_DIM, true), topMargin(12));
        card.addView(persona, fieldParams());

        EditText apiKey = field("", getString(R.string.settings_call_api_key_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        card.addView(text(getString(R.string.settings_call_api_key_label), 13, TEXT_DIM, true), topMargin(12));
        card.addView(apiKey, fieldParams());
        EditText appId = field("", getString(R.string.settings_call_app_id_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD);
        card.addView(text(getString(R.string.settings_call_app_id_label), 13, TEXT_DIM, true), topMargin(12));
        card.addView(appId, fieldParams());
        EditText accessKey = field("", getString(R.string.settings_call_access_key_hint),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        card.addView(text(getString(R.string.settings_call_access_key_label), 13, TEXT_DIM, true), topMargin(12));
        card.addView(accessKey, fieldParams());

        Button saveCall = button(getString(R.string.action_save), false);
        saveCall.setOnClickListener(v -> {
            call.setEnabled(callEnabled.isChecked());
            int idx = mode.getSelectedItemPosition();
            call.setAnswerMode(idx == 0 ? AnswerMode.ALL : idx == 1 ? AnswerMode.SELECTED_CONTACTS
                    : idx == 2 ? AnswerMode.TIMEOUT : AnswerMode.OFF);
            int aIdx = audioMode.getSelectedItemPosition();
            call.setAudioModeWire(aIdx == 1 ? me.hyunseob.droidpod.shell.ShellCallAudio.DIRECT
                    : aIdx == 2 ? me.hyunseob.droidpod.shell.ShellCallAudio.REDIRECT
                    : me.hyunseob.droidpod.shell.ShellCallAudio.AUTO);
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

        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        callTestVolcButton = button(getString(R.string.settings_call_test_volc), false);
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
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        testLp.rightMargin = dp(8);
        actionRow.addView(callTestVolcButton, testLp);

        Button refreshCallBtn = button(getString(R.string.settings_call_refresh_status), false);
        refreshCallBtn.setOnClickListener(v -> CallManager.get(this).refreshReadiness(this::updateCallUi));
        actionRow.addView(refreshCallBtn, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        card.addView(actionRow, topMargin(8));

        callCredTestText = text("", 12, TEXT_DIM, false);
        callCredTestText.setLineSpacing(dp(2), 1f);
        callCredTestText.setVisibility(View.GONE);
        card.addView(callCredTestText, topMargin(8));

        updateCallUi();
        return card;
    }

    private void updateCallUi() {
        if (callBadge == null || callStatusText == null) return;
        CallManager.UiSnapshot s = CallManager.get(this).uiSnapshot();
        boolean ready = s.enabled && s.phonePermissions && s.companionReady
                && s.audioVerified && s.credentialsConfigured;
        if (s.aiActive) {
            setText(callBadge, getString(R.string.call_badge_active));
            callBadge.setTextColor(GREEN_TEXT);
        } else if (!s.enabled) {
            setText(callBadge, getString(R.string.call_badge_off));
            callBadge.setTextColor(TEXT_DIM);
        } else if (ready) {
            setText(callBadge, getString(R.string.call_badge_ready));
            callBadge.setTextColor(GREEN_TEXT);
        } else {
            setText(callBadge, getString(R.string.call_badge_not_ready));
            callBadge.setTextColor(AMBER_TEXT);
        }

        String ok = getString(R.string.call_status_yes);
        String no = getString(R.string.call_status_no);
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
        String summary = getString(R.string.call_status_summary,
                s.phonePermissions ? ok : no,
                s.companionReady ? ok : no,
                s.audioVerified ? ok : no,
                s.credentialsConfigured ? getString(R.string.call_status_saved) : getString(R.string.call_status_not_saved),
                live);
        if (!s.detail.isEmpty()) {
            summary = summary + "\n" + getString(R.string.call_status_detail, s.detail);
        }
        setText(callStatusText, summary);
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

    private LinearLayout buildScriptsCard() {
        LinearLayout card = card();
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(text(getString(R.string.settings_scripts_title), 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        scriptsBadge = text("", 12, TEXT_DIM, true);
        header.addView(scriptsBadge, wrap());
        card.addView(header);

        TextView desc = text(getString(R.string.settings_scripts_desc), 12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        card.addView(desc, topMargin(4));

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
        return card;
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
        handler.post(refresher);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ShellManager.get().setStateListener(null);
        handler.removeCallbacks(refresher);
    }

    private LinearLayout buildVirtualDisplayCard() {
        LinearLayout vdCard = card();
        LinearLayout header = new LinearLayout(this);
        header.setGravity(Gravity.CENTER_VERTICAL);
        header.addView(text(getString(R.string.settings_vdisplay_title), 16, TEXT, true),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        vdisplayBadge = text("", 12, TEXT_DIM, true);
        header.addView(vdisplayBadge, wrap());
        vdCard.addView(header);

        TextView desc = text(getString(R.string.settings_vdisplay_desc), 12, TEXT_DIM, false);
        desc.setLineSpacing(dp(2), 1f);
        vdCard.addView(desc, topMargin(4));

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
        });
        TextView vdDesc = text(getString(R.string.settings_vdisplay_enable_desc), 12, TEXT_DIM, false);
        vdDesc.setLineSpacing(dp(2), 1f);
        vdCard.addView(settingRow(getString(R.string.settings_vdisplay_enable_title), vdDesc, vdisplaySwitch), topMargin(14));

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
        shizukuActionButton.setOnClickListener(v -> ShellManager.get().connectShizukuOrRequest(this));
        Button adbCopyButton = button(getString(R.string.settings_shell_adb_copy), false);
        adbCopyButton.setOnClickListener(v -> copyAdbHelperCommand());
        vdCard.addView(buttonRow(shizukuActionButton, adbCopyButton), topMargin(14));

        rootActionButton = button(getString(R.string.settings_shell_root_start), false);
        rootActionButton.setOnClickListener(v -> ShellManager.get().startWithRootAsync(this));
        vdCard.addView(rootActionButton, topMargin(8));
        return vdCard;
    }

    private void updateShellUi() {
        if (vdisplayBadge == null) return;
        ShellManager mgr = ShellManager.get();
        boolean ready = mgr.isReady();
        if (ready) {
            setText(vdisplayBadge, getString(R.string.settings_vdisplay_badge_ready, mgr.getMode().wireName));
            vdisplayBadge.setTextColor(GREEN_TEXT);
        } else {
            setText(vdisplayBadge, getString(R.string.settings_vdisplay_badge_off));
            vdisplayBadge.setTextColor(TEXT_DIM);
        }
        boolean vdOn = Prefs.virtualDisplayEnabled(this);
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
            if (shizukuReady) {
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
        col.addView(detail, topMargin(2));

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

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
