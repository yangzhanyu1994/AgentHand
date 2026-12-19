package me.hyunseob.droidpod.display;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.SweepGradient;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.DisplayCutout;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.hyunseob.droidpod.shell.ShellBridge;
import me.hyunseob.droidpod.shell.ShellManager;

/**
 * 基于 {@link WindowManager.LayoutParams#TYPE_ACCESSIBILITY_OVERLAY} 的灵动岛与实时画中画浮窗：
 * - 方案 B 灵动岛：左侧为四芒星 + 自绘 60fps 滚字（「Muse执行 · 实时步骤」），中间避让前摄挖孔，右侧显示应用名与三色动态图标；
 * - 任务结束或主动收尾时切为「已完成」并外圈整体闪烁 3 次后自动隐藏；点击灵动岛可居中展开实时画面。
 */
public final class PipOverlay {

    public static final String WINDOW_TITLE = "DroidPodPipOverlay";

    public static final class Labels {
        public String pillText = "AgentHand";
        public String callerExecFormat = "%1$s";
        public String workingText = "Active";
        public String completedText = "Done";
        public String loadingPreview = "Loading screen…";
        public String takeover = "Take over";
        public String handBack = "Hand back";
        public String back = "Back";
        public String mute = "Mute";
        public String unmute = "Unmute";
        public String hide = "Hide";
        public String close = "Close";
        public String pause = "Pause";
    }

    public interface HostActions {
        void onPauseAgent();
    }

    private static final int COLOR_ISLAND_BG = 0xFF090B0F;
    private static final int COLOR_PANEL_BG = 0xFF11141B;
    private static final int COLOR_HEADER_BG = 0xEE0B0D12;
    private static final int COLOR_BORDER_IDLE = 0xFF2A3038;
    private static final int COLOR_AMBER = 0xFFF0B072;
    private static final int COLOR_COMPLETE_GLOW = 0xFF34D399;
    private static final int COLOR_TEXT = 0xFFF1F3F5;
    private static final int COLOR_TEXT_SUB = 0xEBFFFFFF;
    private static final int COLOR_TEXT_DIM = 0xFF9BA3B0;
    private static final int COLOR_BTN = 0xFF262C34;
    private static final int COLOR_BTN_ACTIVE = 0xFF1F7A31;

    private static final int COMPLETION_FLASH_COUNT = 3;
    private static final float COMPLETION_CYCLE_SEC = 0.40f;

    private static final int ANIM_IDLE = 0;
    private static final int ANIM_ENTERING = 1;
    private static final int ANIM_COMPLETING = 2;
    private static final int ANIM_EXITING = 3;

    private static final int VORTEX_ICE = 0xFFE0F2FE;
    private static final int VORTEX_CYAN = 0xFF38BDF8;
    private static final int VORTEX_BLUE = 0xFF2563EB;
    private static final int VORTEX_DEEP = 0xFF1D4ED8;

    private static final int[] GEMINI_COLORS = {
            0xFF4285F4,
            0xFF9B72CB,
            0xFFE96488,
            0xFF38BDF8,
            0xFF4285F4
    };
    private static final float[] GEMINI_POSITIONS = {0f, 0.25f, 0.5f, 0.75f, 1f};

    private static final int EXPANDED_WIDTH_DP = 224;
    private static final int EXPANDED_LANDSCAPE_WIDTH_DP = 268;
    private static final int EXPANDED_HEADER_DP = 32;
    private static final int EXPANDED_RADIUS_DP = 16;
    private static final int MARGIN_DP = 12;

    private final AccessibilityService service;
    private final WindowManager wm;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService touchExec = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "droidpod-pip-touch");
        t.setDaemon(true);
        return t;
    });
    private final Labels labels;
    private final HostActions hostActions;
    private final float density;
    private final float touchSlop;
    private final Map<String, String> appLabelCache = new HashMap<>();

    private IslandRootLayout rootView;
    private WindowManager.LayoutParams lp;
    private LinearLayout islandBar;
    private MarqueeTextView tickerView;
    private View cutoutSpacer;
    private TextView appLabelView;
    private WaveBarsView waveBarsView;

    private LinearLayout expandedContainer;
    private TextView expandedTitleView;
    private TextView closeBtn;
    private FrameLayout previewFrame;
    private TextView loadingTextView;
    private FrameView frameView;
    private LinearLayout controlsBar;
    private TextView takeoverBtn;
    private TextView backBtn;
    private TextView muteBtn;
    private TextView hideBtn;
    private TextView pauseBtn;
    private BorderOverlayView borderView;
    private VortexOverlayView vortexView;

    private volatile boolean shown;
    private boolean expanded;
    private boolean needsAttention;
    private boolean manualTakeover;
    private boolean userDraggedExpanded;
    private boolean completionFlashing;
    private float completionElapsedSec;

    // 灵动岛展开/收回蓝色漩涡动效状态机（全程纯 Canvas 裁剪绘制，零每帧 WindowManager relayout）
    private int animPhase = ANIM_IDLE;
    private float phaseElapsedSec;
    private float vortexAngleDeg;
    private float morphWidthFraction = 1f;
    private float morphShellAlpha = 1f;
    private float morphBorderAlpha = 1f;
    private float morphContentAlpha = 1f;
    private float morphVortexAlpha;
    private float morphVortexScale = 1f;

    private Bitmap currentBitmap;
    private int logicalWidth;
    private int logicalHeight;
    private boolean hasAppliedFrameSize;

    // 流光、跑马灯与完成闪烁动画状态（仅在窗口可见时驱动）
    private float glowAngleDeg;
    private float wavePhase;
    private float breathPhase;
    private boolean animRunning;
    private long lastAnimNanos;

    private final Choreographer.FrameCallback animCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!animRunning || !shown || borderView == null) {
                animRunning = false;
                return;
            }
            float dt = lastAnimNanos == 0L ? 0.016f : (frameTimeNanos - lastAnimNanos) / 1_000_000_000f;
            dt = clamp(dt, 0f, 0.05f);
            lastAnimNanos = frameTimeNanos;

            glowAngleDeg = (glowAngleDeg + 110f * dt) % 360f;
            wavePhase = (wavePhase + 5.4f * dt) % (float) (Math.PI * 2.0);
            breathPhase = (breathPhase + 3.2f * dt) % (float) (Math.PI * 2.0);

            if (!expanded && animPhase == ANIM_IDLE && tickerView != null) {
                tickerView.advance(dt);
            }

            if (animPhase == ANIM_ENTERING) {
                phaseElapsedSec += dt;
                vortexAngleDeg = (vortexAngleDeg + 760f * dt) % 360f;
                PipPhysics.IslandMorphFrame frame = PipPhysics.sampleIslandEnter(phaseElapsedSec);
                applyMorphFrame(frame);
                if (frame.finished) {
                    animPhase = ANIM_IDLE;
                    phaseElapsedSec = 0f;
                    applySteadyMorphVisuals();
                }
            } else if (animPhase == ANIM_COMPLETING) {
                completionElapsedSec += dt;
                float total = COMPLETION_FLASH_COUNT * COMPLETION_CYCLE_SEC;
                if (completionElapsedSec >= total) {
                    // 完成提示 3 次闪烁播完后，无缝衔接收拢至摄像头中心的蓝色漩涡退场动效
                    completionFlashing = false;
                    completionElapsedSec = 0f;
                    borderView.setCompletionFlash(false, 0f);
                    startExitingMorph();
                } else {
                    float intensity = PipPhysics.completionFlashIntensity(
                            completionElapsedSec, COMPLETION_FLASH_COUNT, COMPLETION_CYCLE_SEC);
                    borderView.setCompletionFlash(true, intensity);
                    applySteadyMorphVisuals();
                }
            } else if (animPhase == ANIM_EXITING) {
                phaseElapsedSec += dt;
                vortexAngleDeg = (vortexAngleDeg - 920f * dt) % 360f;
                PipPhysics.IslandMorphFrame frame = PipPhysics.sampleIslandExit(phaseElapsedSec);
                applyMorphFrame(frame);
                if (frame.finished) {
                    hideImmediatelyOnMain();
                    return;
                }
            } else {
                int attentionAlpha = Math.round((0.55f + 0.45f * (float) Math.sin(breathPhase)) * 255);
                borderView.setCompletionFlash(false, 0f);
                borderView.setGlowState(glowAngleDeg, needsAttention, attentionAlpha);
                applySteadyMorphVisuals();
                if (!expanded && waveBarsView != null) {
                    waveBarsView.setPhase(wavePhase);
                }
            }
            Choreographer.getInstance().postFrameCallback(this);
        }
    };

    public PipOverlay(AccessibilityService service, Labels labels, HostActions hostActions) {
        this.service = service;
        this.wm = (WindowManager) service.getSystemService(Context.WINDOW_SERVICE);
        this.labels = labels != null ? labels : new Labels();
        this.hostActions = hostActions;
        this.density = service.getResources().getDisplayMetrics().density;
        this.touchSlop = ViewConfiguration.get(service).getScaledTouchSlop();
        syncInitialAspect();
    }

    private void syncInitialAspect() {
        VirtualDisplayController vd = VirtualDisplayController.get();
        int vw = vd.getLogicalWidth();
        int vh = vd.getLogicalHeight();
        if (vw > 0 && vh > 0) {
            this.logicalWidth = vw;
            this.logicalHeight = vh;
            return;
        }
        int[] scr = screenMetrics();
        this.logicalWidth = scr[0];
        this.logicalHeight = scr[1];
    }

    public void show() {
        mainHandler.post(() -> {
            if (shown) {
                cancelCompletionOrExitIfActive();
                updateControlsState();
                if (expanded && (currentBitmap == null || currentBitmap.isRecycled())) {
                    VirtualDisplayController.get().pushCachedPreview();
                }
                startAnimIfNeeded();
                return;
            }
            syncInitialAspect();
            hasAppliedFrameSize = false;
            expanded = false;
            userDraggedExpanded = false;
            ensureViews();
            if (wm == null) return;
            startEnteringMorph();
            updateControlsState();
            try {
                applyCurrentLayout(false);
                wm.addView(rootView, lp);
                shown = true;
                updateLayoutSizeAndSnap(false);
                applyMorphVisuals();
                startAnimIfNeeded();
                VirtualDisplayController.get().pushCachedPreview();
            } catch (Throwable ignored) {
                shown = false;
                animPhase = ANIM_IDLE;
            }
        });
    }

    public void hide() {
        mainHandler.post(() -> {
            if (!shown) return;
            if (!expanded) {
                if (animPhase != ANIM_EXITING) {
                    startExitingMorph();
                    startAnimIfNeeded();
                }
                return;
            }
            hideImmediatelyOnMain();
        });
    }

    /** 立即卸载浮窗并停止动画帧回调（用于息屏、暂停与服务销毁，避免黑屏空跑）。 */
    public void hideImmediately() {
        mainHandler.post(this::hideImmediatelyOnMain);
    }

    /** 任务完成时收起为灵动岛胶囊，显示「已完成」并外圈整体闪烁 3 次后自动播放漩涡收回隐藏。 */
    public void flashCompletionAndHide() {
        mainHandler.post(() -> {
            if (!shown) return;
            if (animPhase == ANIM_COMPLETING || animPhase == ANIM_EXITING) return;
            if (expanded) {
                expanded = false;
                userDraggedExpanded = false;
                if (manualTakeover) {
                    manualTakeover = false;
                    VirtualDisplayController.get().setManualTakeover(false);
                }
                VirtualDisplayController.get().setPipExpanded(false);
                VirtualDisplayController.get().setInteractiveQuality(false);
            }
            animPhase = ANIM_COMPLETING;
            phaseElapsedSec = 0f;
            completionFlashing = true;
            completionElapsedSec = 0f;
            applySteadyMorphVisuals();
            CompletionFeedback.playAsync(service);
            updateControlsState();
            updateLayoutSizeAndSnap(true);
            startAnimIfNeeded();
        });
    }

    private void hideImmediatelyOnMain() {
        stopAnim();
        animPhase = ANIM_IDLE;
        phaseElapsedSec = 0f;
        completionFlashing = false;
        completionElapsedSec = 0f;
        morphWidthFraction = 1f;
        morphShellAlpha = 1f;
        morphBorderAlpha = 1f;
        morphContentAlpha = 1f;
        morphVortexAlpha = 0f;
        morphVortexScale = 1f;
        if (borderView != null) {
            borderView.setCompletionFlash(false, 0f);
            borderView.setCapsuleMorph(false, 1f, 1f);
        }
        if (vortexView != null) {
            vortexView.setVortexState(0f, 0f, 1f, false);
        }
        if (manualTakeover) {
            setTakeoverInternal(false);
        }
        if (shown && wm != null && rootView != null) {
            try {
                wm.removeViewImmediate(rootView);
            } catch (Throwable ignored) {
            }
        }
        shown = false;
        expanded = false;
        userDraggedExpanded = false;
        hasAppliedFrameSize = false;
        VirtualDisplayController.get().setPipExpanded(false);
        VirtualDisplayController.get().setInteractiveQuality(false);
        if (currentBitmap != null) {
            currentBitmap.recycle();
            currentBitmap = null;
        }
        if (frameView != null) {
            frameView.setBitmap(null);
        }
    }

    private void startEnteringMorph() {
        animPhase = ANIM_ENTERING;
        phaseElapsedSec = 0f;
        vortexAngleDeg = 0f;
        completionFlashing = false;
        completionElapsedSec = 0f;
        applyMorphFrame(PipPhysics.sampleIslandEnter(0f));
    }

    private void startExitingMorph() {
        animPhase = ANIM_EXITING;
        phaseElapsedSec = 0f;
        completionFlashing = false;
        completionElapsedSec = 0f;
        applyMorphFrame(PipPhysics.sampleIslandExit(0f));
    }

    private void cancelCompletionOrExitIfActive() {
        if (animPhase == ANIM_COMPLETING) {
            animPhase = ANIM_IDLE;
            phaseElapsedSec = 0f;
            completionFlashing = false;
            completionElapsedSec = 0f;
            if (borderView != null) {
                borderView.setCompletionFlash(false, 0f);
            }
            applySteadyMorphVisuals();
            return;
        }
        if (animPhase == ANIM_EXITING) {
            float curWidth = morphWidthFraction;
            completionFlashing = false;
            completionElapsedSec = 0f;
            if (curWidth < 0.90f) {
                animPhase = ANIM_ENTERING;
                phaseElapsedSec = 0.34f + 0.44f * clamp(curWidth, 0f, 1f);
                applyMorphFrame(PipPhysics.sampleIslandEnter(phaseElapsedSec));
            } else {
                animPhase = ANIM_IDLE;
                phaseElapsedSec = 0f;
                applySteadyMorphVisuals();
            }
        }
    }

    private void applyMorphFrame(PipPhysics.IslandMorphFrame frame) {
        morphWidthFraction = frame.widthFraction;
        morphShellAlpha = frame.shellAlpha;
        morphBorderAlpha = frame.borderAlpha;
        morphContentAlpha = frame.contentAlpha;
        morphVortexAlpha = frame.vortexAlpha;
        morphVortexScale = frame.vortexScale;
        applyMorphVisuals();
    }

    private void applySteadyMorphVisuals() {
        morphWidthFraction = 1f;
        morphShellAlpha = 1f;
        morphBorderAlpha = 1f;
        morphContentAlpha = 1f;
        morphVortexAlpha = 0f;
        morphVortexScale = 1f;
        applyMorphVisuals();
    }

    private void applyMorphVisuals() {
        if (rootView == null) return;
        if (expanded) {
            rootView.setClipToOutline(true);
            rootView.setMorphMode(false, 1f, 1f);
            if (islandBar != null) islandBar.setAlpha(1f);
            if (borderView != null) borderView.setCapsuleMorph(false, 1f, 1f);
            if (vortexView != null) vortexView.setVortexState(0f, 0f, 1f, false);
            return;
        }
        rootView.setClipToOutline(false);
        rootView.setMorphMode(true, morphWidthFraction, morphShellAlpha);
        if (islandBar != null) islandBar.setAlpha(morphContentAlpha);
        if (borderView != null) borderView.setCapsuleMorph(true, morphWidthFraction, morphBorderAlpha);
        if (vortexView != null) {
            vortexView.setVortexState(vortexAngleDeg, morphVortexAlpha, morphVortexScale, animPhase == ANIM_EXITING);
        }
    }

    public void setNeedsAttention(boolean attention) {
        mainHandler.post(() -> {
            this.needsAttention = attention;
            updateBorderStyle();
            if (shown) startAnimIfNeeded();
        });
    }

    public boolean isShown() {
        return shown;
    }

    public void showWithFrame(Bitmap bitmap, int lw, int lh) {
        mainHandler.post(() -> {
            if (shown) {
                cancelCompletionOrExitIfActive();
                applyFrameOnMain(bitmap, lw, lh);
                startAnimIfNeeded();
                return;
            }
            if (lw > 0 && lh > 0) {
                logicalWidth = lw;
                logicalHeight = lh;
                hasAppliedFrameSize = true;
            } else {
                syncInitialAspect();
                hasAppliedFrameSize = false;
            }
            expanded = false;
            userDraggedExpanded = false;
            ensureViews();
            if (wm == null) {
                if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
                return;
            }
            currentBitmap = bitmap;
            if (frameView != null) {
                frameView.setBitmap(bitmap);
            }
            startEnteringMorph();
            updateControlsState();
            try {
                applyCurrentLayout(false);
                wm.addView(rootView, lp);
                shown = true;
                updateLayoutSizeAndSnap(false);
                applyMorphVisuals();
                startAnimIfNeeded();
            } catch (Throwable ignored) {
                shown = false;
                animPhase = ANIM_IDLE;
                if (frameView != null) frameView.setBitmap(null);
                if (currentBitmap != null && !currentBitmap.isRecycled()) {
                    currentBitmap.recycle();
                }
                currentBitmap = null;
            }
        });
    }

    public void updateFrame(Bitmap bitmap, int lw, int lh) {
        mainHandler.post(() -> {
            if (!shown) {
                if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
                return;
            }
            applyFrameOnMain(bitmap, lw, lh);
        });
    }

    private void applyFrameOnMain(Bitmap bitmap, int lw, int lh) {
        boolean sizeChanged = lw > 0 && lh > 0
                && (!hasAppliedFrameSize || lw != logicalWidth || lh != logicalHeight);
        if (lw > 0 && lh > 0) {
            logicalWidth = lw;
            logicalHeight = lh;
            hasAppliedFrameSize = true;
        }
        Bitmap old = currentBitmap;
        currentBitmap = bitmap;
        if (frameView != null) {
            frameView.setBitmap(bitmap);
        }
        if (loadingTextView != null) {
            loadingTextView.setVisibility(hasUsableFrame() ? View.GONE : View.VISIBLE);
        }
        if (old != null && old != bitmap && !old.isRecycled()) {
            old.recycle();
        }
        if (sizeChanged && expanded) {
            updateLayoutSizeAndSnap(false);
        }
    }

    public void refreshControls() {
        mainHandler.post(this::updateControlsState);
    }

    public void destroy() {
        hideImmediately();
        touchExec.shutdownNow();
    }

    private void ensureViews() {
        if (rootView != null) return;

        rootView = new IslandRootLayout(service);
        rootView.setPadding(0, 0, 0, 0);
        rootView.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                int w = view.getWidth();
                int h = view.getHeight();
                if (w <= 0 || h <= 0) return;
                float radius = expanded ? dp(EXPANDED_RADIUS_DP) : (Math.min(w, h) / 2f);
                outline.setRoundRect(0, 0, w, h, radius);
            }
        });
        rootView.setClipToOutline(false);

        // 1. 顶部居中灵动岛胶囊态（背景交由 IslandRootLayout 按当前展开宽度统一绘制与裁剪）
        islandBar = new LinearLayout(service);
        islandBar.setOrientation(LinearLayout.HORIZONTAL);
        islandBar.setGravity(Gravity.CENTER_VERTICAL);
        islandBar.setBackgroundColor(Color.TRANSPARENT);
        islandBar.setPadding(dp(10), dp(4), dp(10), dp(4));
        islandBar.setOnClickListener(v -> {
            cancelCompletionOrExitIfActive();
            setExpanded(true);
        });
        rootView.setClippedChild(islandBar);

        LinearLayout leftSlot = new LinearLayout(service);
        leftSlot.setOrientation(LinearLayout.HORIZONTAL);
        leftSlot.setGravity(Gravity.CENTER_VERTICAL | Gravity.START);
        SparkIconView pillSpark = new SparkIconView(service);
        LinearLayout.LayoutParams pillSparkLp = new LinearLayout.LayoutParams(dp(12), dp(12));
        pillSparkLp.rightMargin = dp(5);
        leftSlot.addView(pillSpark, pillSparkLp);

        tickerView = new MarqueeTextView(service, density);
        leftSlot.addView(tickerView, new LinearLayout.LayoutParams(
                0, dp(20), 1f));
        islandBar.addView(leftSlot, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        cutoutSpacer = new View(service);
        islandBar.addView(cutoutSpacer, new LinearLayout.LayoutParams(dp(18), dp(1)));

        LinearLayout rightSlot = new LinearLayout(service);
        rightSlot.setOrientation(LinearLayout.HORIZONTAL);
        rightSlot.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
        appLabelView = new TextView(service);
        appLabelView.setTextColor(COLOR_TEXT_SUB);
        appLabelView.setTextSize(11.5f);
        appLabelView.setSingleLine(true);
        appLabelView.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams appTextLp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        appTextLp.rightMargin = dp(5);
        rightSlot.addView(appLabelView, appTextLp);

        waveBarsView = new WaveBarsView(service);
        rightSlot.addView(waveBarsView, new LinearLayout.LayoutParams(dp(10), dp(10)));
        islandBar.addView(rightSlot, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        rootView.addView(islandBar, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 2. 点击灵动岛展开的后台实时浮窗态
        expandedContainer = new LinearLayout(service);
        expandedContainer.setOrientation(LinearLayout.VERTICAL);
        expandedContainer.setBackgroundColor(COLOR_PANEL_BG);

        LinearLayout headerBar = new LinearLayout(service);
        headerBar.setOrientation(LinearLayout.HORIZONTAL);
        headerBar.setGravity(Gravity.CENTER_VERTICAL);
        headerBar.setBackgroundColor(COLOR_HEADER_BG);
        headerBar.setPadding(dp(9), dp(4), dp(7), dp(4));

        SparkIconView headerSpark = new SparkIconView(service);
        LinearLayout.LayoutParams headerSparkLp = new LinearLayout.LayoutParams(dp(12), dp(12));
        headerSparkLp.rightMargin = dp(6);
        headerBar.addView(headerSpark, headerSparkLp);

        expandedTitleView = new TextView(service);
        expandedTitleView.setTextColor(COLOR_TEXT);
        expandedTitleView.setTextSize(11.5f);
        expandedTitleView.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        expandedTitleView.setSingleLine(true);
        expandedTitleView.setEllipsize(TextUtils.TruncateAt.END);
        headerBar.addView(expandedTitleView, new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        closeBtn = new TextView(service);
        closeBtn.setText("×");
        closeBtn.setTextColor(COLOR_TEXT);
        closeBtn.setTextSize(13f);
        closeBtn.setGravity(Gravity.CENTER);
        closeBtn.setPadding(0, 0, 0, 0);
        GradientDrawable closeBg = new GradientDrawable();
        closeBg.setShape(GradientDrawable.OVAL);
        closeBg.setColor(0x28FFFFFF);
        closeBtn.setBackground(closeBg);
        closeBtn.setOnClickListener(v -> setExpanded(false));
        LinearLayout.LayoutParams closeLp = new LinearLayout.LayoutParams(dp(22), dp(22));
        closeLp.leftMargin = dp(6);
        headerBar.addView(closeBtn, closeLp);

        expandedContainer.addView(headerBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(EXPANDED_HEADER_DP)));

        previewFrame = new FrameLayout(service);
        previewFrame.setBackgroundColor(0xFF141820);

        loadingTextView = new TextView(service);
        loadingTextView.setText(labels.loadingPreview);
        loadingTextView.setTextColor(COLOR_TEXT_DIM);
        loadingTextView.setTextSize(12f);
        loadingTextView.setGravity(Gravity.CENTER);
        previewFrame.addView(loadingTextView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        frameView = new FrameView(service);
        previewFrame.addView(frameView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        expandedContainer.addView(previewFrame, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        controlsBar = new LinearLayout(service);
        controlsBar.setOrientation(LinearLayout.VERTICAL);
        controlsBar.setBackgroundColor(COLOR_HEADER_BG);
        controlsBar.setPadding(dp(6), dp(6), dp(6), dp(6));

        LinearLayout row1 = new LinearLayout(service);
        row1.setOrientation(LinearLayout.HORIZONTAL);
        row1.setGravity(Gravity.CENTER);
        takeoverBtn = makeChipButton(labels.takeover, v -> setTakeoverInternal(!manualTakeover));
        backBtn = makeChipButton(labels.back, v -> sendBackToVirtualDisplay());
        row1.addView(takeoverBtn, rowWeightLp(true));
        row1.addView(backBtn, rowWeightLp(false));

        LinearLayout row2 = new LinearLayout(service);
        row2.setOrientation(LinearLayout.HORIZONTAL);
        row2.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams row2Lp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        row2Lp.topMargin = dp(4);
        muteBtn = makeChipButton(labels.mute, v -> toggleMute());
        hideBtn = makeChipButton(labels.close, v -> touchExec.execute(() -> VirtualDisplayController.get().release()));
        pauseBtn = makeChipButton(labels.pause, v -> {
            if (hostActions != null) hostActions.onPauseAgent();
        });
        row2.addView(muteBtn, rowWeightLp(true));
        row2.addView(hideBtn, rowWeightLp(true));
        row2.addView(pauseBtn, rowWeightLp(false));

        controlsBar.addView(row1);
        controlsBar.addView(row2, row2Lp);
        expandedContainer.addView(controlsBar, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT));

        rootView.addView(expandedContainer, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 3. 顶层流光边框层（仅描边，不拦截点击或触摸事件）
        borderView = new BorderOverlayView(service);
        rootView.addView(borderView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 4. 摄像头中心蓝色漩涡特效层（仅在展开/收回过渡时可见，不拦截触摸）
        vortexView = new VortexOverlayView(service);
        rootView.addView(vortexView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        lp = new WindowManager.LayoutParams(
                dp(236),
                dp(30),
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.setTitle(WINDOW_TITLE);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            lp.setFitInsetsTypes(0);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
        }

        attachWindowTouchHandler();
        updateControlsState();
    }

    private void attachWindowTouchHandler() {
        frameView.setOnTouchListener(new View.OnTouchListener() {
            private float downRawX;
            private float downRawY;
            private int startX;
            private int startY;
            private boolean dragging;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (!expanded) return false;
                if (manualTakeover) {
                    forwardTouchToVirtualDisplay(v, event);
                    return true;
                }
                int action = event.getActionMasked();
                switch (action) {
                    case MotionEvent.ACTION_DOWN:
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startX = lp.x;
                        startY = lp.y;
                        dragging = false;
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                            dragging = true;
                        }
                        if (dragging) {
                            userDraggedExpanded = true;
                            int[] scr = screenMetrics();
                            int[] insets = screenInsets();
                            int maxX = Math.max(0, scr[0] - lp.width);
                            int minY = insets[0];
                            int maxY = Math.max(minY, scr[1] - lp.height - insets[1]);
                            lp.x = Math.round(clamp(startX + dx, 0, maxX));
                            lp.y = Math.round(clamp(startY + dy, minY, maxY));
                            safeUpdateLayout();
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        return true;
                    default:
                        return false;
                }
            }
        });
    }

    private void forwardTouchToVirtualDisplay(View view, MotionEvent event) {
        int displayId = VirtualDisplayController.get().getDisplayId();
        if (displayId <= 0) return;
        int vw = view.getWidth();
        int vh = view.getHeight();
        if (vw <= 0 || vh <= 0) return;

        int lw = VirtualDisplayController.get().getLogicalWidth();
        int lh = VirtualDisplayController.get().getLogicalHeight();
        if (lw <= 0 || lh <= 0) return;

        final int action = event.getAction();
        final long downTime = event.getDownTime();
        final long eventTime = event.getEventTime();
        final int count = event.getPointerCount();
        final int[] ids = new int[count];
        final float[] xs = new float[count];
        final float[] ys = new float[count];
        for (int i = 0; i < count; i++) {
            ids[i] = event.getPointerId(i);
            xs[i] = clamp(event.getX(i) / vw, 0f, 1f) * lw;
            ys[i] = clamp(event.getY(i) / vh, 0f, 1f) * lh;
        }
        touchExec.execute(() -> {
            ShellBridge bridge = ShellManager.get().bridge();
            if (bridge != null) {
                try {
                    bridge.injectTouchEvent(displayId, action, downTime, eventTime, ids, xs, ys);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void setExpanded(boolean exp) {
        if (this.expanded == exp) return;
        this.expanded = exp;
        if (!exp && manualTakeover) {
            setTakeoverInternal(false);
        }
        if (!exp) {
            userDraggedExpanded = false;
        }
        if (exp) {
            animPhase = ANIM_IDLE;
            phaseElapsedSec = 0f;
            completionFlashing = false;
            completionElapsedSec = 0f;
            if (borderView != null) {
                borderView.setCompletionFlash(false, 0f);
            }
        }
        VirtualDisplayController.get().setPipExpanded(exp);
        VirtualDisplayController.get().setInteractiveQuality(exp);
        if (exp && !hasUsableFrame()) {
            VirtualDisplayController.get().pushCachedPreview();
        }
        applySteadyMorphVisuals();
        updateControlsState();
        updateLayoutSizeAndSnap(true);
    }

    private void setTakeoverInternal(boolean takeover) {
        this.manualTakeover = takeover;
        VirtualDisplayController.get().setManualTakeover(takeover);
        updateControlsState();
    }

    private void sendBackToVirtualDisplay() {
        int displayId = VirtualDisplayController.get().getDisplayId();
        if (displayId <= 0) return;
        touchExec.execute(() -> {
            ShellBridge bridge = ShellManager.get().bridge();
            if (bridge != null) {
                try {
                    bridge.injectKey(displayId, KeyEvent.KEYCODE_BACK);
                } catch (Throwable ignored) {
                }
            }
        });
    }

    private void toggleMute() {
        String pkg = VirtualDisplayController.get().getActivePackage();
        if (pkg.isEmpty()) return;
        touchExec.execute(() -> {
            VirtualDisplayController.get().toggleMutePackage(pkg);
            refreshControls();
        });
    }

    private void updateControlsState() {
        if (rootView == null) return;
        islandBar.setVisibility(expanded ? View.GONE : View.VISIBLE);
        expandedContainer.setVisibility(expanded ? View.VISIBLE : View.GONE);
        if (loadingTextView != null) {
            loadingTextView.setVisibility(expanded && !hasUsableFrame() ? View.VISIBLE : View.GONE);
        }

        VirtualDisplayController vd = VirtualDisplayController.get();
        String callerName = PipPhysics.stripCallerDetails(vd.getActiveCallerName(), labels.pillText, 10);
        String callerExecPrefix = labels.callerExecFormat.contains("%1$s")
                ? labels.callerExecFormat.replace("%1$s", callerName)
                : callerName;
        String pkg = vd.getActivePackage();
        String appText = PipPhysics.formatDisplayName(resolveAppLabel(pkg), labels.workingText, 8);
        String stepText = completionFlashing
                ? labels.completedText
                : PipPhysics.formatDisplayName(vd.getActiveStepText(), appText, 24);
        String ticker = PipPhysics.buildIslandTicker(callerExecPrefix, stepText);

        if (tickerView != null) {
            tickerView.setText(ticker);
        }
        if (appLabelView != null) {
            appLabelView.setText(appText);
        }
        if (expandedTitleView != null) {
            String title = callerName.equals(appText) ? callerName : (callerName + " · " + appText);
            expandedTitleView.setText(title);
        }

        takeoverBtn.setText(manualTakeover ? labels.handBack : labels.takeover);
        setChipFill(takeoverBtn, manualTakeover ? COLOR_BTN_ACTIVE : COLOR_BTN);

        boolean muted = !pkg.isEmpty() && vd.isPackageMuted(pkg);
        muteBtn.setText(muted ? labels.unmute : labels.mute);
        muteBtn.setEnabled(!pkg.isEmpty());
        muteBtn.setAlpha(pkg.isEmpty() ? 0.5f : 1f);

        updateBorderStyle();
        rootView.invalidateOutline();
    }

    private String resolveAppLabel(String pkg) {
        if (pkg == null || pkg.isEmpty()
                || "android".equals(pkg)
                || "com.android.systemui".equals(pkg)
                || service.getPackageName().equals(pkg)) {
            return labels.workingText;
        }
        synchronized (appLabelCache) {
            String cached = appLabelCache.get(pkg);
            if (cached != null) return cached;
        }
        String resolved = labels.workingText;
        try {
            PackageManager pm = service.getPackageManager();
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence cs = pm.getApplicationLabel(ai);
            if (cs != null) {
                String s = cs.toString().trim();
                if (!s.isEmpty()) resolved = s;
            }
        } catch (Throwable ignored) {
        }
        synchronized (appLabelCache) {
            if (appLabelCache.size() > 64) appLabelCache.clear();
            appLabelCache.put(pkg, resolved);
        }
        return resolved;
    }

    private void updateBorderStyle() {
        if (rootView == null || borderView == null) return;
        float radius = expanded ? dp(EXPANDED_RADIUS_DP) : (lp != null ? Math.min(lp.width, lp.height) / 2f : dp(15));
        borderView.setStyle(radius, dp(2));
        if (completionFlashing) {
            float intensity = PipPhysics.completionFlashIntensity(
                    completionElapsedSec, COMPLETION_FLASH_COUNT, COMPLETION_CYCLE_SEC);
            borderView.setCompletionFlash(true, intensity);
        } else {
            int attentionAlpha = Math.round((0.55f + 0.45f * (float) Math.sin(breathPhase)) * 255);
            borderView.setCompletionFlash(false, 0f);
            borderView.setGlowState(glowAngleDeg, needsAttention, attentionAlpha);
        }
    }

    private void startAnimIfNeeded() {
        if (animRunning || !shown) return;
        animRunning = true;
        lastAnimNanos = 0L;
        Choreographer.getInstance().postFrameCallback(animCallback);
    }

    private void stopAnim() {
        animRunning = false;
        Choreographer.getInstance().removeFrameCallback(animCallback);
    }

    private void updateLayoutSizeAndSnap(boolean forceApply) {
        if (!shown || lp == null || rootView == null) return;
        if (applyCurrentLayout(forceApply)) {
            updateBorderStyle();
            rootView.invalidateOutline();
            safeUpdateLayout();
        }
    }

    /** 计算并写入当前形态的窗口坐标与尺寸；返回是否发生变化。 */
    private boolean applyCurrentLayout(boolean force) {
        int[] scr = screenMetrics();
        int prevW = lp.width;
        int prevH = lp.height;
        int prevX = lp.x;
        int prevY = lp.y;

        if (!expanded) {
            Rect cutout = topCutoutRect();
            int cutoutW = cutout.width() > 0 ? cutout.width() : 0;
            int desiredW = Math.round(clamp(dp(236) + cutoutW / 2f, dp(210), dp(260)));

            PipPhysics.IslandLayout layout = PipPhysics.computeIslandLayout(
                    scr[0],
                    cutout.left, cutout.top, cutout.right, cutout.bottom,
                    desiredW,
                    dp(30),
                    dp(4),
                    dp(58),
                    dp(18));

            if (cutoutSpacer != null && cutoutSpacer.getLayoutParams() != null
                    && cutoutSpacer.getLayoutParams().width != layout.cutoutGap) {
                cutoutSpacer.getLayoutParams().width = layout.cutoutGap;
                cutoutSpacer.requestLayout();
            }
            lp.width = layout.width;
            lp.height = layout.height;
            lp.x = layout.x;
            lp.y = layout.y;
        } else {
            int[] insets = screenInsets();
            float aspect = (float) Math.max(1, logicalHeight) / Math.max(1, logicalWidth);
            int targetW = dp(logicalWidth > logicalHeight ? EXPANDED_LANDSCAPE_WIDTH_DP : EXPANDED_WIDTH_DP);

            int headerH = dp(EXPANDED_HEADER_DP);
            controlsBar.measure(
                    View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            int controlsH = Math.max(dp(64), controlsBar.getMeasuredHeight());

            int maxTotalH = Math.round(scr[1] * (logicalWidth > logicalHeight ? 0.56f : 0.70f));
            int maxPreviewH = Math.max(dp(96), maxTotalH - headerH - controlsH);
            int previewH = Math.max(dp(96), Math.round(targetW * aspect));
            if (previewH > maxPreviewH) {
                previewH = maxPreviewH;
                targetW = Math.max(dp(176), Math.round(previewH / aspect));
                controlsBar.measure(
                        View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
                controlsH = Math.max(dp(64), controlsBar.getMeasuredHeight());
            }
            int targetH = headerH + previewH + controlsH;

            lp.width = targetW;
            lp.height = targetH;
            if (!userDraggedExpanded) {
                lp.x = Math.max(dp(MARGIN_DP), (scr[0] - targetW) / 2);
                lp.y = Math.max(insets[0] + dp(6), dp(38));
            } else {
                lp.x = Math.round(clamp(lp.x, 0, Math.max(0, scr[0] - targetW)));
                lp.y = Math.round(clamp(lp.y, insets[0], Math.max(insets[0], scr[1] - targetH - insets[1])));
            }
        }

        return force
                || Math.abs(lp.width - prevW) >= dp(2)
                || Math.abs(lp.height - prevH) >= dp(2)
                || lp.x != prevX
                || lp.y != prevY;
    }

    private Rect topCutoutRect() {
        Rect out = new Rect();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && wm != null) {
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    DisplayCutout cutout = wm.getCurrentWindowMetrics().getWindowInsets().getDisplayCutout();
                    if (cutout != null) {
                        out.set(cutout.getBoundingRectTop());
                    }
                } else if (wm.getDefaultDisplay() != null) {
                    DisplayCutout cutout = wm.getDefaultDisplay().getCutout();
                    if (cutout != null) {
                        out.set(cutout.getBoundingRectTop());
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        return out;
    }

    private int[] screenInsets() {
        int topInset = dp(28);
        int bottomInset = dp(32);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
            try {
                android.graphics.Insets insets = wm.getCurrentWindowMetrics().getWindowInsets()
                        .getInsetsIgnoringVisibility(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
                topInset = Math.max(topInset, insets.top);
                bottomInset = Math.max(bottomInset, insets.bottom);
            } catch (Throwable ignored) {
            }
        }
        return new int[]{topInset, bottomInset};
    }

    @SuppressWarnings("deprecation")
    private int[] screenMetrics() {
        DisplayMetrics dm = new DisplayMetrics();
        if (wm != null && wm.getDefaultDisplay() != null) {
            wm.getDefaultDisplay().getRealMetrics(dm);
        } else {
            dm = service.getResources().getDisplayMetrics();
        }
        return new int[]{Math.max(1, dm.widthPixels), Math.max(1, dm.heightPixels)};
    }

    private boolean hasUsableFrame() {
        return currentBitmap != null && !currentBitmap.isRecycled();
    }

    private void safeUpdateLayout() {
        if (shown && wm != null && rootView != null && rootView.isAttachedToWindow()) {
            try {
                wm.updateViewLayout(rootView, lp);
            } catch (Throwable ignored) {
            }
        }
    }

    private TextView makeChipButton(String text, View.OnClickListener onClick) {
        TextView tv = new TextView(service);
        tv.setText(text);
        tv.setTextColor(COLOR_TEXT);
        tv.setTextSize(11f);
        tv.setGravity(Gravity.CENTER);
        tv.setSingleLine(true);
        tv.setPadding(dp(6), dp(5), dp(6), dp(5));
        setChipFill(tv, COLOR_BTN);
        tv.setOnClickListener(onClick);
        return tv;
    }

    private void setChipFill(View v, int color) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color);
        d.setCornerRadius(dp(8));
        d.setStroke(1, COLOR_BORDER_IDLE);
        v.setBackground(d);
    }

    private LinearLayout.LayoutParams rowWeightLp(boolean withRightMargin) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
        if (withRightMargin) p.rightMargin = dp(4);
        return p;
    }

    private int dp(int v) {
        return Math.max(1, Math.round(v * density));
    }

    private static float clamp(float v, float min, float max) {
        return Math.max(min, Math.min(max, v));
    }

    /**
     * 自绘 60fps 平滑跑马灯文本控件：
     * 不依赖 Android 系统 animator_duration_scale，开着极速模式也能流畅横向滚动显示长步骤。
     */
    private static final class MarqueeTextView extends View {
        private static final float PAUSE_SEC = 0.55f;

        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float speedPxPerSec;
        private final float gapPx;
        private String text = "";
        private float textWidth;
        private float scrollOffset;
        private float pauseElapsed;

        MarqueeTextView(Context ctx, float density) {
            super(ctx);
            paint.setColor(COLOR_TEXT);
            paint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            paint.setTextSize(TypedValue.applyDimension(
                    TypedValue.COMPLEX_UNIT_SP, 11.5f, ctx.getResources().getDisplayMetrics()));
            this.speedPxPerSec = 34f * density;
            this.gapPx = 24f * density;
        }

        void setText(String newText) {
            String clean = newText == null ? "" : newText;
            if (clean.equals(this.text)) return;
            this.text = clean;
            this.textWidth = paint.measureText(clean);
            this.scrollOffset = 0f;
            this.pauseElapsed = 0f;
            invalidate();
        }

        void advance(float dtSec) {
            if (text.isEmpty() || getWidth() <= 0) return;
            int avail = getWidth() - getPaddingLeft() - getPaddingRight();
            if (avail <= 0 || textWidth <= avail) {
                if (scrollOffset != 0f) {
                    scrollOffset = 0f;
                    invalidate();
                }
                return;
            }
            if (pauseElapsed < PAUSE_SEC) {
                pauseElapsed += dtSec;
                return;
            }
            float period = textWidth + gapPx;
            scrollOffset += speedPxPerSec * dtSec;
            if (scrollOffset >= period) {
                scrollOffset = 0f;
                pauseElapsed = 0f;
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (text.isEmpty()) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            int left = getPaddingLeft();
            int right = w - getPaddingRight();
            if (right <= left) return;

            Paint.FontMetrics fm = paint.getFontMetrics();
            float baseline = h / 2f - (fm.ascent + fm.descent) / 2f;

            canvas.save();
            canvas.clipRect(left, 0, right, h);
            int avail = right - left;
            if (textWidth <= avail) {
                canvas.drawText(text, left, baseline, paint);
            } else {
                float x1 = left - scrollOffset;
                canvas.drawText(text, x1, baseline, paint);
                float period = textWidth + gapPx;
                float x2 = x1 + period;
                if (x2 < right) {
                    canvas.drawText(text, x2, baseline, paint);
                }
            }
            canvas.restore();
        }
    }

    /** 原生绘制 Gemini 四芒星微标，不引入额外图片资源。 */
    private static final class SparkIconView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private int lastW;
        private int lastH;

        SparkIconView(Context ctx) {
            super(ctx);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (w != lastW || h != lastH) {
                lastW = w;
                lastH = h;
                paint.setShader(new LinearGradient(
                        0f, 0f, w, h,
                        new int[]{0xFF60A5FA, 0xFFC084FC, 0xFFF472B6},
                        null,
                        Shader.TileMode.CLAMP));
                float cx = w / 2f;
                float cy = h / 2f;
                float r = Math.min(w, h) * 0.48f;
                float inner = r * 0.28f;
                path.reset();
                path.moveTo(cx, cy - r);
                path.quadTo(cx + inner, cy - inner, cx + r, cy);
                path.quadTo(cx + inner, cy + inner, cx, cy + r);
                path.quadTo(cx - inner, cy + inner, cx - r, cy);
                path.quadTo(cx - inner, cy - inner, cx, cy - r);
                path.close();
            }
            canvas.drawPath(path, paint);
        }
    }

    /** 胶囊右侧随流光同步律动的 3 条迷你呼吸状态条。 */
    private static final class WaveBarsView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final int[] colors = {0xFF60A5FA, 0xFFC084FC, 0xFFF472B6};
        private float phase;

        WaveBarsView(Context ctx) {
            super(ctx);
        }

        void setPhase(float phase) {
            this.phase = phase;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float barW = Math.max(1.5f, w / 5.5f);
            float gap = (w - barW * 3f) / 2f;
            float cy = h / 2f;
            for (int i = 0; i < 3; i++) {
                float ratio = 0.42f + 0.50f * (0.5f + 0.5f * (float) Math.sin(phase + i * 1.15f));
                float bh = Math.max(barW, h * ratio);
                float left = i * (barW + gap);
                paint.setColor(colors[i]);
                canvas.drawRoundRect(left, cy - bh / 2f, left + barW, cy + bh / 2f, barW / 2f, barW / 2f, paint);
            }
        }
    }

    /** 直接把当前虚拟屏缩略帧按等比铺满并裁剪圆角渲染到画布。 */
    private static final class FrameView extends View {
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final RectF dst = new RectF();
        private Bitmap bitmap;

        FrameView(Context ctx) {
            super(ctx);
        }

        void setBitmap(Bitmap bmp) {
            this.bitmap = bmp;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            Bitmap bmp = bitmap;
            if (bmp == null || bmp.isRecycled()) {
                return;
            }
            int vw = getWidth();
            int vh = getHeight();
            if (vw <= 0 || vh <= 0) return;
            float bw = bmp.getWidth();
            float bh = bmp.getHeight();
            if (bw <= 0 || bh <= 0) return;
            float scale = Math.max(vw / bw, vh / bh);
            float dw = bw * scale;
            float dh = bh * scale;
            float left = (vw - dw) / 2f;
            float top = (vh - dh) / 2f;
            dst.set(left, top, left + dw, top + dh);
            canvas.drawBitmap(bmp, null, dst, paint);
        }
    }

    /**
     * 在最外沿绘制旋转的 Gemini 四色流光边框：
     * - 胶囊展开/收回态下跟随当前动态宽度从正圆向左右平滑延展与收缩；
     * - 注意态切换为琥珀色脉冲呼吸边框；
     * - 任务完成闪烁态切换为全周翡翠绿高亮 3 次脉冲提示。
     */
    private static final class BorderOverlayView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix shaderMatrix = new Matrix();
        private SweepGradient gradient;
        private int lastW;
        private int lastH;
        private float radiusPx;
        private float strokePx;
        private float angleDeg;
        private boolean attention;
        private int attentionAlpha = 230;
        private boolean completionFlashing;
        private float completionIntensity;
        private boolean capsuleMorph = true;
        private float widthFraction = 1f;
        private float borderAlpha = 1f;

        BorderOverlayView(Context ctx) {
            super(ctx);
            paint.setStyle(Paint.Style.STROKE);
        }

        void setStyle(float radiusPx, float strokePx) {
            if (this.radiusPx != radiusPx || this.strokePx != strokePx) {
                this.radiusPx = radiusPx;
                this.strokePx = strokePx;
                invalidate();
            }
        }

        void setCapsuleMorph(boolean active, float widthFraction, float alpha) {
            float wf = clamp(widthFraction, 0f, 1f);
            float a = clamp(alpha, 0f, 1f);
            if (this.capsuleMorph != active || this.widthFraction != wf || this.borderAlpha != a) {
                this.capsuleMorph = active;
                this.widthFraction = wf;
                this.borderAlpha = a;
                invalidate();
            }
        }

        void setGlowState(float angleDeg, boolean attention, int attentionAlpha) {
            this.angleDeg = angleDeg;
            this.attention = attention;
            this.attentionAlpha = attentionAlpha;
            invalidate();
        }

        void setCompletionFlash(boolean active, float intensity) {
            this.completionFlashing = active;
            this.completionIntensity = intensity;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (strokePx <= 0f || borderAlpha <= 0.005f) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            float left = 0f;
            float right = w;
            if (capsuleMorph) {
                float minW = Math.min(w, h);
                float curW = minW + (w - minW) * widthFraction;
                left = (w - curW) / 2f;
                right = left + curW;
            }

            float drawStroke = strokePx;
            float cx = w / 2f;
            float cy = h / 2f;
            if (completionFlashing) {
                drawStroke = strokePx * (1f + 0.65f * completionIntensity);
                int alpha = Math.round((0.12f + 0.88f * completionIntensity) * borderAlpha * 255f);
                paint.setShader(null);
                paint.setAlpha(alpha);
                paint.setColor((COLOR_COMPLETE_GLOW & 0x00FFFFFF) | ((alpha & 0xFF) << 24));
            } else if (attention) {
                int alpha = Math.round(attentionAlpha * borderAlpha);
                paint.setShader(null);
                paint.setAlpha(alpha);
                paint.setColor((COLOR_AMBER & 0x00FFFFFF) | ((alpha & 0xFF) << 24));
            } else {
                if (gradient == null || w != lastW || h != lastH) {
                    lastW = w;
                    lastH = h;
                    gradient = new SweepGradient(cx, cy, GEMINI_COLORS, GEMINI_POSITIONS);
                }
                shaderMatrix.setRotate(angleDeg, cx, cy);
                gradient.setLocalMatrix(shaderMatrix);
                paint.setColor(0xFFFFFFFF);
                paint.setShader(gradient);
                paint.setAlpha(Math.round(borderAlpha * 255f));
            }

            paint.setStrokeWidth(drawStroke);
            float inset = drawStroke / 2f;
            float baseRadius = capsuleMorph ? (h / 2f) : radiusPx;
            float r = Math.max(0f, Math.min(baseRadius - inset, (right - left) / 2f - inset));
            canvas.drawRoundRect(left + inset, inset, right - inset, h - inset, r, r, paint);
        }
    }

    /**
     * 零抖动灵动岛动态裁剪根容器：
     * 保持 WindowManager 尺寸固定，仅在画布层以摄像头中心对称缩放深空黑底与胶囊内容裁剪路径。
     */
    private static final class IslandRootLayout extends FrameLayout {
        private final Paint bgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path capsulePath = new Path();
        private View clippedChild;
        private boolean morphActive = true;
        private float widthFraction = 1f;
        private float shellAlpha = 1f;

        IslandRootLayout(Context ctx) {
            super(ctx);
            bgPaint.setStyle(Paint.Style.FILL);
            bgPaint.setColor(COLOR_ISLAND_BG);
        }

        void setClippedChild(View child) {
            this.clippedChild = child;
        }

        void setMorphMode(boolean active, float widthFraction, float shellAlpha) {
            float wf = clamp(widthFraction, 0f, 1f);
            float sa = clamp(shellAlpha, 0f, 1f);
            if (this.morphActive != active || this.widthFraction != wf || this.shellAlpha != sa) {
                this.morphActive = active;
                this.widthFraction = wf;
                this.shellAlpha = sa;
                invalidate();
            }
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (!morphActive || w <= 0 || h <= 0) {
                super.dispatchDraw(canvas);
                return;
            }
            float minW = Math.min(w, h);
            float curW = minW + (w - minW) * widthFraction;
            float left = (w - curW) / 2f;
            float right = left + curW;
            float radius = h / 2f;

            if (shellAlpha > 0.005f) {
                bgPaint.setColor(COLOR_ISLAND_BG);
                bgPaint.setAlpha(Math.round(shellAlpha * 255f));
                canvas.drawRoundRect(left, 0f, right, h, radius, radius, bgPaint);
            }
            capsulePath.reset();
            capsulePath.addRoundRect(left, 0f, right, h, radius, radius, Path.Direction.CW);
            super.dispatchDraw(canvas);
        }

        @Override
        protected boolean drawChild(Canvas canvas, View child, long drawingTime) {
            if (morphActive && child == clippedChild) {
                int save = canvas.save();
                canvas.clipPath(capsulePath);
                boolean result = super.drawChild(canvas, child, drawingTime);
                canvas.restoreToCount(save);
                return result;
            }
            return super.drawChild(canvas, child, drawingTime);
        }
    }

    /**
     * 摄像头正中心科技蓝漩涡特效层（全预分配对象，零每帧 GC）：
     * 由柔和蓝色光晕、双弧旋转外环和 3 主 + 3 副对称螺旋臂组成。
     */
    private static final class VortexOverlayView extends View {
        private static final int[] RING_COLORS = {
                0x001D4ED8, VORTEX_BLUE, VORTEX_CYAN, VORTEX_ICE,
                0x001D4ED8, VORTEX_BLUE, VORTEX_CYAN, 0x001D4ED8
        };
        private static final float[] RING_POSITIONS = {
                0.00f, 0.14f, 0.28f, 0.36f,
                0.50f, 0.64f, 0.78f, 1.00f
        };

        private final Paint haloPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint armPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint subArmPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Matrix shaderMatrix = new Matrix();
        private final RectF arcRect = new RectF();
        private final Path armPath = new Path();
        private RadialGradient haloShader;
        private SweepGradient ringShader;
        private int lastW;
        private int lastH;

        private float angleDeg;
        private float alpha;
        private float scale = 1f;
        private boolean inward;

        VortexOverlayView(Context ctx) {
            super(ctx);
            haloPaint.setStyle(Paint.Style.FILL);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeCap(Paint.Cap.ROUND);
            armPaint.setStyle(Paint.Style.STROKE);
            armPaint.setStrokeCap(Paint.Cap.ROUND);
            subArmPaint.setStyle(Paint.Style.STROKE);
            subArmPaint.setStrokeCap(Paint.Cap.ROUND);
        }

        void setVortexState(float angleDeg, float alpha, float scale, boolean inward) {
            float a = clamp(alpha, 0f, 1f);
            float s = Math.max(0.1f, scale);
            if (this.angleDeg != angleDeg || this.alpha != a || this.scale != s || this.inward != inward) {
                this.angleDeg = angleDeg;
                this.alpha = a;
                this.scale = s;
                this.inward = inward;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (alpha <= 0.005f) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;

            float cx = w / 2f;
            float cy = h / 2f;
            float baseR = Math.max(4f, h / 2f);
            if (haloShader == null || ringShader == null || w != lastW || h != lastH) {
                lastW = w;
                lastH = h;
                haloShader = new RadialGradient(
                        cx, cy, baseR * 1.15f,
                        new int[]{0x9938BDF8, 0x662563EB, 0x001D4ED8},
                        new float[]{0.15f, 0.58f, 1.0f},
                        Shader.TileMode.CLAMP);
                ringShader = new SweepGradient(cx, cy, RING_COLORS, RING_POSITIONS);
            }

            float maxR = baseR * scale;

            // 1. 柔和蓝色背景光晕
            canvas.save();
            canvas.scale(scale, scale, cx, cy);
            haloPaint.setShader(haloShader);
            haloPaint.setAlpha(Math.round(alpha * 220f));
            canvas.drawCircle(cx, cy, baseR * 1.15f, haloPaint);
            canvas.restore();

            // 2. 双弧电光蓝旋转外环
            shaderMatrix.setRotate(angleDeg, cx, cy);
            ringShader.setLocalMatrix(shaderMatrix);
            ringPaint.setShader(ringShader);
            ringPaint.setStrokeWidth(Math.max(1.8f, baseR * 0.16f));
            ringPaint.setAlpha(Math.round(alpha * 245f));
            float ringR = maxR * 0.78f;
            arcRect.set(cx - ringR, cy - ringR, cx + ringR, cy + ringR);
            canvas.drawOval(arcRect, ringPaint);

            // 3. 3 条主螺旋臂 + 偏转 60° 的 3 条副旋臂（随展开/收回方向旋出或旋入）
            float dir = inward ? -1f : 1f;
            float mainStroke = Math.max(1.4f, baseR * 0.13f);
            float subStroke = Math.max(1.0f, baseR * 0.08f);
            armPaint.setStrokeWidth(mainStroke);
            subArmPaint.setStrokeWidth(subStroke);

            for (int arm = 0; arm < 3; arm++) {
                float baseAngle = angleDeg + arm * 120f;
                drawSpiralArm(canvas, cx, cy, maxR * 0.36f, maxR * 0.90f, baseAngle, 128f * dir, armPaint, VORTEX_CYAN, Math.round(alpha * 235f));
                drawSpiralArm(canvas, cx, cy, maxR * 0.32f, maxR * 0.72f, baseAngle + 60f, 102f * dir, subArmPaint, VORTEX_ICE, Math.round(alpha * 195f));
            }
        }

        private void drawSpiralArm(
                Canvas canvas,
                float cx,
                float cy,
                float rStart,
                float rEnd,
                float startDeg,
                float sweepDeg,
                Paint paint,
                int color,
                int paintAlpha) {
            final int segs = 10;
            armPath.reset();
            for (int i = 0; i <= segs; i++) {
                float t = (float) i / segs;
                float r = rStart + (rEnd - rStart) * t;
                double rad = Math.toRadians(startDeg + sweepDeg * t);
                float x = cx + (float) (Math.cos(rad) * r);
                float y = cy + (float) (Math.sin(rad) * r);
                if (i == 0) armPath.moveTo(x, y);
                else armPath.lineTo(x, y);
            }
            paint.setColor(color);
            paint.setAlpha(paintAlpha);
            canvas.drawPath(armPath, paint);
        }
    }
}
