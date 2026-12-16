package me.hyunseob.droidpod.display;

import android.accessibilityservice.AccessibilityService;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Choreographer;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.VelocityTracker;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewOutlineProvider;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import me.hyunseob.droidpod.shell.ShellBridge;
import me.hyunseob.droidpod.shell.ShellManager;

/**
 * 基于 {@link WindowManager.LayoutParams#TYPE_ACCESSIBILITY_OVERLAY} 的全局画中画浮窗。
 * 无需额外「悬浮窗」权限，用户可在任意应用上层实时观察 Agent 后台虚拟屏动态，
 * 并支持拖拽吸边、点击展开、手动接管触摸操作、返回、静音切换、隐藏成胶囊与一键暂停。
 */
public final class PipOverlay {

    public static final String WINDOW_TITLE = "DroidPodPipOverlay";

    public static final class Labels {
        public String pillText = "DroidPod";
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

    private static final int COLOR_GLASS = 0xEE181C22;
    private static final int COLOR_BORDER_IDLE = 0xFF2A3038;
    private static final int COLOR_GREEN = 0xFF3FB950;
    private static final int COLOR_AMBER = 0xFFF0B072;
    private static final int COLOR_TEXT = 0xFFF1F3F5;
    private static final int COLOR_BTN = 0xFF262C34;
    private static final int COLOR_BTN_ACTIVE = 0xFF1F7A31;

    private static final int COLLAPSED_WIDTH_DP = 96;
    private static final int EXPANDED_WIDTH_DP = 224;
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

    private FrameLayout rootView;
    private WindowManager.LayoutParams lp;
    private FrameView frameView;
    private BorderOverlayView borderView;
    private LinearLayout controlsBar;
    private TextView closeBtn;
    private TextView takeoverBtn;
    private TextView backBtn;
    private TextView muteBtn;
    private TextView hideBtn;
    private TextView pauseBtn;
    private LinearLayout closedPill;
    private View closedDot;

    private volatile boolean shown;
    private boolean expanded;
    private boolean closed;
    private boolean needsAttention;
    private boolean manualTakeover;

    private Bitmap currentBitmap;
    private int logicalWidth;
    private int logicalHeight;
    private boolean hasAppliedFrameSize;
    private PipPhysics.Corner corner = PipPhysics.Corner.BOTTOM_END;

    // 弹簧动画状态
    private final PipPhysics.Spring spring = new PipPhysics.Spring(0.36f, 1.0f);
    private final PipPhysics.Motion motionX = new PipPhysics.Motion(0f, 0f);
    private final PipPhysics.Motion motionY = new PipPhysics.Motion(0f, 0f);
    private boolean animatingSpring;
    private long lastSpringNanos;

    // 呼吸脉冲与状态光边框
    private float breathPhase;
    private boolean breathRunning;
    private final Runnable breathTick = new Runnable() {
        @Override
        public void run() {
            if (!shown) {
                breathRunning = false;
                return;
            }
            breathPhase = (breathPhase + 0.08f) % (float) (Math.PI * 2.0);
            updateBorderStyle();
            if (needsAttention || !closed) {
                mainHandler.postDelayed(this, 60L);
            } else {
                breathRunning = false;
            }
        }
    };

    private final Choreographer.FrameCallback springCallback = new Choreographer.FrameCallback() {
        @Override
        public void doFrame(long frameTimeNanos) {
            if (!animatingSpring || !shown || lp == null || rootView == null) {
                animatingSpring = false;
                return;
            }
            float dt = lastSpringNanos == 0L ? 0.016f : (frameTimeNanos - lastSpringNanos) / 1_000_000_000f;
            lastSpringNanos = frameTimeNanos;
            PipPhysics.Bounds b = currentBounds();
            float tx = b.x(corner);
            float ty = b.y(corner);
            spring.step(motionX, tx, dt);
            spring.step(motionY, ty, dt);
            lp.x = Math.round(motionX.position);
            lp.y = Math.round(motionY.position);
            safeUpdateLayout();
            if (spring.settled(motionX, tx) && spring.settled(motionY, ty)) {
                lp.x = Math.round(tx);
                lp.y = Math.round(ty);
                safeUpdateLayout();
                animatingSpring = false;
            } else {
                Choreographer.getInstance().postFrameCallback(this);
            }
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
                updateControlsState();
                if (currentBitmap == null || currentBitmap.isRecycled()) {
                    VirtualDisplayController.get().pushCachedPreview();
                }
                return;
            }
            syncInitialAspect();
            hasAppliedFrameSize = false;
            ensureViews();
            if (wm == null) return;
            updateControlsState();
            try {
                PipPhysics.Bounds b = currentBounds();
                lp.x = Math.round(b.x(corner));
                lp.y = Math.round(b.y(corner));
                wm.addView(rootView, lp);
                shown = true;
                updateLayoutSizeAndSnap(false);
                startBreathIfNeeded();
                VirtualDisplayController.get().pushCachedPreview();
            } catch (Throwable ignored) {
                shown = false;
            }
        });
    }

    public void hide() {
        mainHandler.post(() -> {
            animatingSpring = false;
            breathRunning = false;
            mainHandler.removeCallbacks(breathTick);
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
            closed = false;
            hasAppliedFrameSize = false;
            VirtualDisplayController.get().setPipExpanded(false);
            if (currentBitmap != null) {
                currentBitmap.recycle();
                currentBitmap = null;
            }
            if (frameView != null) {
                frameView.setBitmap(null);
            }
        });
    }

    public void setNeedsAttention(boolean attention) {
        mainHandler.post(() -> {
            this.needsAttention = attention;
            updateBorderStyle();
            if (shown && attention) startBreathIfNeeded();
        });
    }

    public boolean isShown() {
        return shown;
    }

    public void showWithFrame(Bitmap bitmap, int lw, int lh) {
        mainHandler.post(() -> {
            if (shown) {
                applyFrameOnMain(bitmap, lw, lh);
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
            ensureViews();
            if (wm == null) {
                if (bitmap != null && !bitmap.isRecycled()) bitmap.recycle();
                return;
            }
            currentBitmap = bitmap;
            if (frameView != null) {
                frameView.setBitmap(bitmap);
            }
            updateControlsState();
            try {
                PipPhysics.Bounds b = currentBounds();
                lp.x = Math.round(b.x(corner));
                lp.y = Math.round(b.y(corner));
                wm.addView(rootView, lp);
                shown = true;
                updateLayoutSizeAndSnap(false);
                startBreathIfNeeded();
            } catch (Throwable ignored) {
                shown = false;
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
        if (old != null && old != bitmap && !old.isRecycled()) {
            old.recycle();
        }
        if (sizeChanged && !closed) {
            updateLayoutSizeAndSnap(false);
        }
    }

    public void refreshControls() {
        mainHandler.post(this::updateControlsState);
    }

    public void destroy() {
        hide();
        touchExec.shutdownNow();
    }

    private void ensureViews() {
        if (rootView != null) return;

        rootView = new FrameLayout(service);
        rootView.setPadding(0, 0, 0, 0);
        rootView.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(closed ? 20 : 14));
            }
        });
        rootView.setClipToOutline(true);

        frameView = new FrameView(service);
        rootView.addView(frameView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        // 展开态右上角收起按钮 ×
        closeBtn = makeChipButton("×", v -> setExpanded(false));
        FrameLayout.LayoutParams closeLp = new FrameLayout.LayoutParams(dp(26), dp(26));
        closeLp.gravity = Gravity.TOP | Gravity.END;
        closeLp.setMargins(0, dp(6), dp(6), 0);
        closeBtn.setPadding(0, 0, 0, 0);
        closeBtn.setGravity(Gravity.CENTER);
        rootView.addView(closeBtn, closeLp);

        // 展开态底部控制栏
        controlsBar = new LinearLayout(service);
        controlsBar.setOrientation(LinearLayout.VERTICAL);
        controlsBar.setPadding(dp(6), dp(6), dp(6), dp(6));
        GradientDrawable barBg = new GradientDrawable();
        barBg.setColor(0xD8141619);
        barBg.setCornerRadius(dp(10));
        controlsBar.setBackground(barBg);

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

        FrameLayout.LayoutParams barLp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        barLp.gravity = Gravity.BOTTOM;
        barLp.setMargins(dp(6), 0, dp(6), dp(6));
        rootView.addView(controlsBar, barLp);

        // 收起成最小胶囊形态
        closedPill = new LinearLayout(service);
        closedPill.setOrientation(LinearLayout.HORIZONTAL);
        closedPill.setGravity(Gravity.CENTER_VERTICAL);
        closedPill.setPadding(dp(10), dp(7), dp(12), dp(7));
        closedDot = new View(service);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(COLOR_GREEN);
        closedDot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dp(8), dp(8));
        dotLp.rightMargin = dp(6);
        TextView pillText = new TextView(service);
        pillText.setText(labels.pillText);
        pillText.setTextColor(COLOR_TEXT);
        pillText.setTextSize(12f);
        closedPill.addView(closedDot, dotLp);
        closedPill.addView(pillText);
        closedPill.setOnClickListener(v -> setClosed(false));
        rootView.addView(closedPill, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT));

        borderView = new BorderOverlayView(service);
        rootView.addView(borderView, new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        lp = new WindowManager.LayoutParams(
                dp(COLLAPSED_WIDTH_DP),
                dp(Math.round(COLLAPSED_WIDTH_DP * 2.1f)),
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
            private VelocityTracker tracker;

            @Override
            public boolean onTouch(View v, MotionEvent event) {
                if (manualTakeover && expanded && !closed) {
                    forwardTouchToVirtualDisplay(v, event);
                    return true;
                }
                int action = event.getActionMasked();
                switch (action) {
                    case MotionEvent.ACTION_DOWN:
                        animatingSpring = false;
                        downRawX = event.getRawX();
                        downRawY = event.getRawY();
                        startX = lp.x;
                        startY = lp.y;
                        dragging = false;
                        tracker = VelocityTracker.obtain();
                        tracker.addMovement(event);
                        return true;
                    case MotionEvent.ACTION_MOVE:
                        if (tracker != null) tracker.addMovement(event);
                        float dx = event.getRawX() - downRawX;
                        float dy = event.getRawY() - downRawY;
                        if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                            dragging = true;
                        }
                        if (dragging) {
                            PipPhysics.Bounds b = currentBounds();
                            lp.x = Math.round(clamp(startX + dx, 0, Math.max(0, b.width - b.pipWidth)));
                            lp.y = Math.round(clamp(startY + dy, b.topInset, Math.max(b.topInset, b.height - b.pipHeight - b.bottomInset)));
                            safeUpdateLayout();
                        }
                        return true;
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        float vx = 0f;
                        float vy = 0f;
                        if (tracker != null) {
                            tracker.addMovement(event);
                            tracker.computeCurrentVelocity(1000);
                            vx = tracker.getXVelocity();
                            vy = tracker.getYVelocity();
                            tracker.recycle();
                            tracker = null;
                        }
                        if (dragging) {
                            PipPhysics.Bounds b = currentBounds();
                            corner = PipPhysics.snapCorner(lp.x, lp.y, vx, vy, b);
                            animateSpringToCorner(vx, vy);
                        } else if (action == MotionEvent.ACTION_UP) {
                            if (!expanded) setExpanded(true);
                        }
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
        VirtualDisplayController.get().setPipExpanded(exp && !closed);
        VirtualDisplayController.get().setInteractiveQuality(exp);
        updateControlsState();
        updateLayoutSizeAndSnap(true);
    }

    private void setClosed(boolean isClosed) {
        if (this.closed == isClosed) return;
        this.closed = isClosed;
        if (isClosed && manualTakeover) {
            setTakeoverInternal(false);
        }
        if (isClosed) {
            this.expanded = false;
            VirtualDisplayController.get().setInteractiveQuality(false);
        }
        VirtualDisplayController.get().setPipExpanded(this.expanded && !isClosed);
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
        boolean showPip = !closed;
        frameView.setVisibility(showPip ? View.VISIBLE : View.GONE);
        closeBtn.setVisibility(showPip && expanded ? View.VISIBLE : View.GONE);
        controlsBar.setVisibility(showPip && expanded ? View.VISIBLE : View.GONE);
        closedPill.setVisibility(closed ? View.VISIBLE : View.GONE);
        if (borderView != null) {
            borderView.setVisibility(showPip ? View.VISIBLE : View.GONE);
        }
        rootView.invalidateOutline();

        takeoverBtn.setText(manualTakeover ? labels.handBack : labels.takeover);
        setChipFill(takeoverBtn, manualTakeover ? COLOR_BTN_ACTIVE : COLOR_BTN);

        String pkg = VirtualDisplayController.get().getActivePackage();
        boolean muted = !pkg.isEmpty() && VirtualDisplayController.get().isPackageMuted(pkg);
        muteBtn.setText(muted ? labels.unmute : labels.mute);
        muteBtn.setEnabled(!pkg.isEmpty());
        muteBtn.setAlpha(pkg.isEmpty() ? 0.5f : 1f);

        updateBorderStyle();
    }

    private void updateBorderStyle() {
        if (rootView == null) return;
        int strokeColor = needsAttention ? COLOR_AMBER : (VirtualDisplayController.get().isActive() ? COLOR_GREEN : COLOR_BORDER_IDLE);
        int alpha = needsAttention
                ? Math.round((0.55f + 0.45f * (float) Math.sin(breathPhase)) * 255)
                : 230;
        int strokeWithAlpha = (strokeColor & 0x00FFFFFF) | (alpha << 24);
        if (closed) {
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(COLOR_GLASS);
            bg.setCornerRadius(dp(20));
            bg.setStroke(dp(1), strokeWithAlpha);
            rootView.setBackground(bg);
        } else {
            rootView.setBackground(null);
            if (borderView != null) {
                borderView.update(dp(14), dp(2), strokeWithAlpha);
            }
        }

        if (closedDot != null && closedDot.getBackground() instanceof GradientDrawable) {
            ((GradientDrawable) closedDot.getBackground()).setColor(needsAttention ? COLOR_AMBER : COLOR_GREEN);
            closedDot.setAlpha(needsAttention ? (0.45f + 0.55f * (float) Math.abs(Math.sin(breathPhase))) : 1f);
        }
    }

    private void startBreathIfNeeded() {
        if (breathRunning || !shown) return;
        breathRunning = true;
        mainHandler.post(breathTick);
    }

    private void updateLayoutSizeAndSnap(boolean animate) {
        if (!shown || lp == null || rootView == null) return;
        if (closed) {
            lp.width = WindowManager.LayoutParams.WRAP_CONTENT;
            lp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            rootView.measure(
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
                    View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
            PipPhysics.Bounds b = currentBoundsWithSize(rootView.getMeasuredWidth(), rootView.getMeasuredHeight());
            lp.x = Math.round(b.x(corner));
            lp.y = Math.round(b.y(corner));
            safeUpdateLayout();
            return;
        }
        float aspect = (float) logicalHeight / Math.max(1, logicalWidth);
        int targetW;
        int targetH;
        if (logicalWidth > logicalHeight) {
            targetW = dp(expanded ? 260 : 148);
            int maxH = Math.round(screenMetrics()[1] * 0.55f);
            targetH = Math.max(dp(72), Math.round(targetW * aspect));
            if (targetH > maxH) {
                targetH = maxH;
                targetW = Math.max(dp(96), Math.round(targetH / aspect));
            }
        } else {
            targetW = dp(expanded ? EXPANDED_WIDTH_DP : COLLAPSED_WIDTH_DP);
            int maxH = Math.round(screenMetrics()[1] * 0.68f);
            targetH = Math.max(dp(120), Math.round(targetW * aspect));
            if (targetH > maxH) {
                targetH = maxH;
                targetW = Math.max(dp(72), Math.round(targetH / aspect));
            }
        }
        lp.width = targetW;
        lp.height = targetH;
        rootView.invalidateOutline();
        PipPhysics.Bounds b = currentBoundsWithSize(targetW, targetH);
        if (animate) {
            safeUpdateLayout();
            animateSpringToCorner(0f, 0f);
        } else {
            lp.x = Math.round(b.x(corner));
            lp.y = Math.round(b.y(corner));
            safeUpdateLayout();
        }
    }

    private void animateSpringToCorner(float vx, float vy) {
        if (lp == null) return;
        motionX.position = lp.x;
        motionX.velocity = vx;
        motionY.position = lp.y;
        motionY.velocity = vy;
        lastSpringNanos = 0L;
        if (!animatingSpring) {
            animatingSpring = true;
            Choreographer.getInstance().postFrameCallback(springCallback);
        }
    }

    private PipPhysics.Bounds currentBounds() {
        int pw = lp != null && lp.width > 0 ? lp.width : (rootView != null ? rootView.getMeasuredWidth() : dp(COLLAPSED_WIDTH_DP));
        int ph = lp != null && lp.height > 0 ? lp.height : (rootView != null ? rootView.getMeasuredHeight() : dp(200));
        return currentBoundsWithSize(pw, ph);
    }

    private PipPhysics.Bounds currentBoundsWithSize(float pw, float ph) {
        int[] scr = screenMetrics();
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
        return new PipPhysics.Bounds(scr[0], scr[1], pw, ph, dp(MARGIN_DP), topInset, bottomInset);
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

    /** 直接把当前虚拟屏缩略帧按等比铺满并裁剪圆角渲染到画布，避免频繁创建 Drawable。 */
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
                canvas.drawColor(0xFF141619);
                return;
            }
            int vw = getWidth();
            int vh = getHeight();
            if (vw <= 0 || vh <= 0) return;
            float bw = bmp.getWidth();
            float bh = bmp.getHeight();
            if (bw <= 0 || bh <= 0) return;
            // 窗口宽高比已与帧对齐，CENTER_CROP 抹平 <=1px 取整误差并保证全框铺满无黑边
            float scale = Math.max(vw / bw, vh / bh);
            float dw = bw * scale;
            float dh = bh * scale;
            float left = (vw - dw) / 2f;
            float top = (vh - dh) / 2f;
            dst.set(left, top, left + dw, top + dh);
            canvas.drawBitmap(bmp, null, dst, paint);
        }
    }

    /** 仅在浮窗最外沿绘制细光边框，不占用内容区也不拦截触摸事件。 */
    private static final class BorderOverlayView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float radiusPx;
        private float strokePx;

        BorderOverlayView(Context ctx) {
            super(ctx);
            paint.setStyle(Paint.Style.STROKE);
        }

        void update(float radiusPx, float strokePx, int color) {
            if (this.radiusPx == radiusPx && this.strokePx == strokePx && paint.getColor() == color) {
                return;
            }
            this.radiusPx = radiusPx;
            this.strokePx = strokePx;
            paint.setStrokeWidth(strokePx);
            paint.setColor(color);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (strokePx <= 0f) return;
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            float inset = strokePx / 2f;
            float r = Math.max(0f, radiusPx - inset);
            canvas.drawRoundRect(inset, inset, w - inset, h - inset, r, r, paint);
        }
    }
}
