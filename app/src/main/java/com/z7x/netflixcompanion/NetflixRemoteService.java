package com.z7x.netflixcompanion;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.system.Os;
import android.system.StructStat;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;

/**
 * TV Remote Exoskeleton for XGIMI Z7X (Android 9 / 2GB RAM + Netflix 9.96.1).
 *
 * Modes:
 * 1) MODE_NATIVE_FOCUS (default in Browsing):
 *    - Tracks Netflix native D-pad focus and wraps it in a vivid Neon-Gold (#FFD600) Focus Frame.
 *    - Rescues Android FocusFinder trap on Home (where Top content_bar_chip_* and Bottom tab_bar_item_*
 *      sibling ComposeViews jump over the overlapping [0,0][1920,1080] lolomo_scrollable_column posters):
 *      pressing UP from Bottom Bar or DOWN from Top Bar (and returning via Back from Details) routes
 *      focus straight into the visible PinotUIEntity poster grid via ACTION_FOCUS.
 *    - Short Menu toggles MODE_NATIVE_FOCUS <-> MODE_FREE_CURSOR.
 * 2) MODE_FREE_CURSOR (optional free pointer in Browsing or fallback in Player):
 *    - Smooth accelerated D-pad bullseye cursor + edge auto-scroll; OK taps.
 * 3) MODE_PLAYBACK (auto-enabled on PlayerActivity):
 *    - Volume +/- -> native XGIMI volume
 *    - OK -> instant Play/Pause via MediaSession (or confirms "Continue Watching" on Interrupter)
 *    - Left / Right -> Rewind 10s / Fast-Forward 10s
 *    - Up / Down -> Previous Episode / Next Episode
 *    - Short Menu -> Open Audio & Subtitles picker (MODE_SUBTITLE_OVERLAY), or fallback to Free Cursor
 *      if a non-standard player overlay is blocking the OSD
 *    - Long Menu -> Companion TV Search
 * 4) MODE_PLAYER_PROMPT (auto-enabled when "Are you still watching?" Interrupter or PostPlay prompt appears):
 *    - Highlights prompt buttons (继续观看 / 从头播放 / 停止播放) with the Neon-Gold Focus Frame;
 *      D-pad steps between buttons, OK clicks the highlighted button and resumes playback cleanly.
 * 5) MODE_SUBTITLE_OVERLAY (active while Audio & Subtitles sheet is open):
 *    - Movable Neon-Gold bullseye cursor pre-positioned on the right-hand Subtitles column;
 *      Short Menu again clicks "应用 (Apply)" and returns to MODE_PLAYBACK.
 */
public class NetflixRemoteService extends AccessibilityService {
    private static final String NETFLIX_PKG = VpnConfigManager.NETFLIX_PKG;

    public static final int MODE_NATIVE_FOCUS = 0;
    public static final int MODE_FREE_CURSOR = 1;
    public static final int MODE_PLAYBACK = 2;
    public static final int MODE_SUBTITLE_OVERLAY = 3;
    public static final int MODE_PLAYER_PROMPT = 4;

    private static volatile boolean serviceConnected = false;

    public static boolean isServiceAlive() {
        return serviceConnected;
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;
    private AudioManager audioManager;
    private OverlayView overlayView;
    private WindowManager.LayoutParams overlayParams;
    private boolean overlayAdded = false;

    private volatile boolean netflixForeground = false;
    private boolean inPlayerActivity = false;
    private int currentMode = MODE_NATIVE_FOCUS;

    private int screenW = 1920;
    private int screenH = 1080;

    // Native Focus Frame bounds (snaps dynamically around focused Netflix poster/button)
    private final RectF nativeFocusRect = new RectF();
    private boolean hasNativeFocus = false;

    // Player Prompt ("还在吗？" Interrupter / PostPlay / Error dialog) selection state
    private final List<Rect> promptButtonRects = new ArrayList<>();
    private int promptFocusIdx = 0;

    // Free Cursor / Subtitle Picker coordinates
    private float cursorX = 960f;
    private float cursorY = 540f;
    private int heldDpadKey = 0;
    private int holdTicks = 0;
    private long lastScrollAt = 0L;

    private String hudText = "";
    private long hudExpireAt = 0L;

    private boolean menuLongHandled = false;
    private int actionKeyCode = KeyEvent.KEYCODE_MENU;
    private int searchKeyCode = 0;
    private long lastPrefsInode = -1L;
    private long lastPrefsMtime = -1L;
    private long lastPrefsSize = -1L;
    private long lastPrefsVersion = -1L;

    private final Runnable menuLongPressTask = () -> {
        menuLongHandled = true;
        openCompanionSearch();
    };

    private boolean nativeDpadHeld = false;
    private int suppressedBarRescueKey = 0;
    private boolean suppressedBarRescueUp = false;
    private final Runnable refreshNativeFocusTask = this::syncNativeFocusedNode;
    private final Runnable rescueHomeTabFocusTask = this::rescueHomeFocusIfTrappedOnTabBar;

    private final Runnable nativeHoldSyncTicker = new Runnable() {
        @Override
        public void run() {
            if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS || !nativeDpadHeld) {
                return;
            }
            syncNativeFocusedNode();
            handler.postDelayed(this, 110L);
        }
    };

    private final Runnable cursorMoveTicker = new Runnable() {
        @Override
        public void run() {
            if (!netflixForeground || !isFreeCursorMode() || heldDpadKey == 0) {
                return;
            }
            holdTicks++;
            float step = Math.min(46f, 13f + holdTicks * 2.6f);
            long now = SystemClock.uptimeMillis();

            switch (heldDpadKey) {
                case KeyEvent.KEYCODE_DPAD_LEFT:
                    cursorX = Math.max(20f, cursorX - step);
                    break;
                case KeyEvent.KEYCODE_DPAD_RIGHT:
                    cursorX = Math.min(screenW - 20f, cursorX + step);
                    break;
                case KeyEvent.KEYCODE_DPAD_UP:
                    cursorY = Math.max(20f, cursorY - step);
                    if (cursorY <= 28f && now - lastScrollAt > 420L) {
                        lastScrollAt = now;
                        scrollScreenAtX(cursorX, false);
                    }
                    break;
                case KeyEvent.KEYCODE_DPAD_DOWN:
                    cursorY = Math.min(screenH - 20f, cursorY + step);
                    if (cursorY >= screenH - 28f && now - lastScrollAt > 420L) {
                        lastScrollAt = now;
                        scrollScreenAtX(cursorX, true);
                    }
                    break;
            }
            if (overlayView != null) {
                overlayView.invalidate();
            }
            handler.postDelayed(this, 28L);
        }
    };

    private final Runnable hideHudTask = () -> {
        if (overlayView != null) {
            overlayView.invalidate();
        }
    };

    private boolean isFreeCursorMode() {
        return currentMode == MODE_FREE_CURSOR || currentMode == MODE_SUBTITLE_OVERLAY;
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        serviceConnected = true;
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        updateScreenMetrics();
        syncRemoteKeyPrefs();
        cursorX = screenW * 0.5f;
        cursorY = screenH * 0.5f;
        ensureOverlay();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null) {
            CharSequence pkg = root.getPackageName();
            if (pkg != null && NETFLIX_PKG.equals(pkg.toString())) {
                netflixForeground = true;
                int[] budget = new int[]{40};
                if (hasNodeIdBounded(root, "playerTappableContainerTestTag", 0, budget)
                        || hasNodeIdBounded(root, "Interrupter", 0, new int[]{30})) {
                    inPlayerActivity = true;
                    currentMode = MODE_PLAYBACK;
                } else {
                    currentMode = MODE_NATIVE_FOCUS;
                    scheduleNativeFocusSync();
                }
                syncKeepScreenOn();
                if (overlayView != null) {
                    overlayView.invalidate();
                }
            }
            root.recycle();
        }
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        int type = event.getEventType();

        // O(1) single-node focus tracking whenever Netflix native D-pad focus moves
        if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS) {
                return;
            }
            AccessibilityNodeInfo src = event.getSource();
            if (src != null) {
                try {
                    Rect r = new Rect();
                    src.getBoundsInScreen(r);
                    applyNativeFocusRectIfValid(r);
                } finally {
                    src.recycle();
                }
            }
            scheduleNativeFocusSync();
            return;
        }

        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }

        CharSequence pkgCs = event.getPackageName();
        if (pkgCs == null) {
            return;
        }
        String pkg = pkgCs.toString();
        CharSequence clsCs = event.getClassName();
        String cls = clsCs != null ? clsCs.toString() : "";

        if (pkg.isEmpty()
                || "com.android.systemui".equals(pkg)
                || pkg.contains("inputmethod")
                || pkg.contains("keyboard")) {
            return;
        }
        // Ignore our own OverlayView notifications, but DO release Netflix key interception
        // when Companion's own MainActivity or Search AlertDialog enters the foreground!
        if (getPackageName().equals(pkg) && !cls.contains("MainActivity") && !cls.contains("Dialog")) {
            return;
        }

        boolean nowNetflix = NETFLIX_PKG.equals(pkg);
        boolean enteringNetflix = nowNetflix && !netflixForeground;
        if (nowNetflix != netflixForeground) {
            netflixForeground = nowNetflix;
            heldDpadKey = 0;
            nativeDpadHeld = false;
            suppressedBarRescueKey = 0;
            handler.removeCallbacks(menuLongPressTask);
            handler.removeCallbacks(cursorMoveTicker);
            handler.removeCallbacks(nativeHoldSyncTicker);
            syncKeepScreenOn();
            if (!netflixForeground) {
                inPlayerActivity = false;
                hasNativeFocus = false;
                promptButtonRects.clear();
                if (overlayView != null) {
                    overlayView.invalidate();
                }
                return;
            }
            updateScreenMetrics();
            syncRemoteKeyPrefs();
            if (!overlayAdded) {
                ensureOverlay();
            }
        }

        if (netflixForeground) {
            if (isPlayerActivityClass(cls)) {
                if (!inPlayerActivity || enteringNetflix || currentMode == MODE_NATIVE_FOCUS || currentMode == MODE_FREE_CURSOR) {
                    inPlayerActivity = true;
                    hasNativeFocus = false;
                    promptButtonRects.clear();
                    currentMode = MODE_PLAYBACK;
                    heldDpadKey = 0;
                    nativeDpadHeld = false;
                    handler.removeCallbacks(cursorMoveTicker);
                    handler.removeCallbacks(nativeHoldSyncTicker);
                    showHud("🎬 观影模式：OK暂停/播放 · 左右快进退 · 上/下切上集/下集 · 短按菜单换字幕");
                }
            } else if (isTopLevelNetflixScreenClass(cls)) {
                if (inPlayerActivity || enteringNetflix
                        || currentMode == MODE_PLAYBACK
                        || currentMode == MODE_SUBTITLE_OVERLAY
                        || currentMode == MODE_PLAYER_PROMPT) {
                    inPlayerActivity = false;
                    currentMode = MODE_NATIVE_FOCUS;
                    hasNativeFocus = false;
                    promptButtonRects.clear();
                    showHud("🟨 选片高亮框跟随已启用 (若遇死角按钮可短按【菜单键】切飞鼠 · 长按菜单搜片)");
                }
                scheduleNativeFocusSync();
            }

            if (overlayView != null) {
                overlayView.invalidate();
            }

            String pendingQuery = VpnConfigManager.consumePendingSearchQuery(this);
            if (!pendingQuery.isEmpty()) {
                handler.postDelayed(() -> injectSearchQueryBounded(pendingQuery), 550L);
            }
        }
    }

    private void scheduleNativeFocusSync() {
        handler.removeCallbacks(refreshNativeFocusTask);
        handler.postDelayed(refreshNativeFocusTask, 60L);
        handler.postDelayed(refreshNativeFocusTask, 200L);
        handler.postDelayed(refreshNativeFocusTask, 380L);
    }

    private void syncNativeFocusedNode() {
        if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS) {
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return;
        }
        try {
            AccessibilityNodeInfo focused = findActualFocusedNode(root);
            if (focused != null) {
                try {
                    Rect r = new Rect();
                    focused.getBoundsInScreen(r);
                    applyNativeFocusRectIfValid(r);
                } finally {
                    focused.recycle();
                }
            }
        } finally {
            root.recycle();
        }
    }

    /**
     * On Android 9 + Jetpack Compose, root.findFocus(FOCUS_INPUT) often returns the host
     * ComposeView ([0,0][1920,1080]) instead of the focused virtual semantics child (e.g. PinotUIEntity).
     * When that happens, descend the semantics tree (bounded <= 200 nodes) to locate the deepest isFocused() node.
     */
    private AccessibilityNodeInfo findActualFocusedNode(AccessibilityNodeInfo root) {
        if (root == null) {
            return null;
        }
        AccessibilityNodeInfo direct = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (direct != null) {
            Rect r = new Rect();
            direct.getBoundsInScreen(r);
            CharSequence clsCs = direct.getClassName();
            String cls = clsCs != null ? clsCs.toString() : "";
            boolean isContainer = cls.contains("ComposeView")
                    || (r.width() >= screenW - 24 && r.height() >= screenH - 24)
                    || (r.width() >= screenW - 24 && (r.top <= 90 || r.bottom >= screenH - 140));
            if (!isContainer && r.width() >= 16 && r.height() >= 16) {
                return direct;
            }
            // Try finding the deepest focused semantics child inside the focused ComposeView first
            int[] subBudget = new int[]{180};
            AccessibilityNodeInfo inner = findDeepestFocusedChild(direct, 0, subBudget);
            direct.recycle();
            if (inner != null) {
                return inner;
            }
        }
        int[] rootBudget = new int[]{200};
        return findDeepestFocusedChild(root, 0, rootBudget);
    }

    private AccessibilityNodeInfo findDeepestFocusedChild(AccessibilityNodeInfo node, int depth, int[] budget) {
        if (node == null || depth > 14 || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        int count = Math.min(node.getChildCount(), 24);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo deeper = findDeepestFocusedChild(child, depth + 1, budget);
                if (deeper != null) {
                    child.recycle();
                    return deeper;
                }
                if (child.isFocused()) {
                    Rect r = new Rect();
                    child.getBoundsInScreen(r);
                    CharSequence clsCs = child.getClassName();
                    String cls = clsCs != null ? clsCs.toString() : "";
                    boolean isFullScreen = r.width() >= screenW - 24 && r.height() >= screenH - 24;
                    if (!isFullScreen && !cls.contains("ComposeView") && r.width() >= 16 && r.height() >= 16) {
                        return child;
                    }
                }
                child.recycle();
            }
        }
        return null;
    }

    private void applyNativeFocusRectIfValid(Rect r) {
        if (r == null) {
            return;
        }
        int w = r.width();
        int h = r.height();
        if (w < 16 || h < 16 || (w >= screenW - 24 && h >= screenH - 24)) {
            return;
        }
        float pad = 6f;
        nativeFocusRect.set(
                Math.max(4f, r.left - pad),
                Math.max(4f, r.top - pad),
                Math.min(screenW - 4f, r.right + pad),
                Math.min(screenH - 4f, r.bottom + pad)
        );
        hasNativeFocus = true;
        cursorX = nativeFocusRect.centerX();
        cursorY = nativeFocusRect.centerY();
        if (overlayView != null) {
            overlayView.invalidate();
        }
    }

    private static boolean isPlayerActivityClass(String cls) {
        return cls != null && (cls.contains("PlayerActivity") || cls.contains(".ui.player."));
    }

    private static boolean isTopLevelNetflixScreenClass(String cls) {
        if (cls == null || cls.isEmpty()) {
            return false;
        }
        if (cls.startsWith("android.") || cls.startsWith("androidx.") || isPlayerActivityClass(cls)) {
            return false;
        }
        return true;
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (!netflixForeground || event == null) {
            return false;
        }
        int keyCode = event.getKeyCode();
        int action = event.getAction();

        // Always pass through Volume Up, Volume Down, Mute, Home, and XGIMI projector hardware keys
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
                || keyCode == KeyEvent.KEYCODE_HOME) {
            heldDpadKey = 0;
            nativeDpadHeld = false;
            handler.removeCallbacks(cursorMoveTicker);
            handler.removeCallbacks(nativeHoldSyncTicker);
            return false;
        }

        if (keyCode == KeyEvent.KEYCODE_BACK) {
            heldDpadKey = 0;
            nativeDpadHeld = false;
            suppressedBarRescueKey = 0;
            handler.removeCallbacks(menuLongPressTask);
            handler.removeCallbacks(cursorMoveTicker);
            handler.removeCallbacks(nativeHoldSyncTicker);
            if (action == KeyEvent.ACTION_UP) {
                if (currentMode == MODE_SUBTITLE_OVERLAY || currentMode == MODE_PLAYER_PROMPT) {
                    promptButtonRects.clear();
                    currentMode = MODE_PLAYBACK;
                    showHud("🎬 已返回观影按键模式");
                } else if (currentMode == MODE_FREE_CURSOR && inPlayerActivity) {
                    currentMode = MODE_PLAYBACK;
                    showHud("🎬 已返回观影按键模式");
                } else if (currentMode == MODE_NATIVE_FOCUS) {
                    scheduleNativeFocusSync();
                    // When returning from Details to Home, Netflix dumps focus onto bottom tab_bar_item_Home.
                    // Auto-rescue focus back into the visible poster grid after transition settles!
                    handler.removeCallbacks(rescueHomeTabFocusTask);
                    handler.postDelayed(rescueHomeTabFocusTask, 420L);
                    handler.postDelayed(rescueHomeTabFocusTask, 900L);
                }
            }
            return false;
        }

        // Hot-reload custom remote keybindings across processes via O(1) mtime check
        syncRemoteKeyPrefs();

        // Dedicated Search shortcut key (optional user-configured single-press key)
        if (searchKeyCode > 0 && keyCode == searchKeyCode) {
            if (action == KeyEvent.ACTION_DOWN && event.getRepeatCount() == 0) {
                heldDpadKey = 0;
                nativeDpadHeld = false;
                handler.removeCallbacks(menuLongPressTask);
                handler.removeCallbacks(cursorMoveTicker);
                handler.removeCallbacks(nativeHoldSyncTicker);
                openCompanionSearch();
            }
            return true;
        }

        // Configurable Action key (default MENU): Long-press -> TV Search; Short-press -> Subtitle / Mode toggle
        if (keyCode == actionKeyCode) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (event.getRepeatCount() == 0) {
                    menuLongHandled = false;
                    handler.removeCallbacks(menuLongPressTask);
                    handler.postDelayed(menuLongPressTask, 550L);
                }
            } else if (action == KeyEvent.ACTION_UP) {
                handler.removeCallbacks(menuLongPressTask);
                if (!menuLongHandled && !event.isCanceled()) {
                    handleShortMenuPress();
                }
            }
            return true;
        }

        if (keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            if (action == KeyEvent.ACTION_DOWN) {
                togglePlayPauseMediaKey();
            }
            return true;
        }

        // ------------------------------------------------------------------
        // MODE_NATIVE_FOCUS (Browsing) with Home Top/Bottom Bar Focus-Trap Rescue
        // ------------------------------------------------------------------
        if (currentMode == MODE_NATIVE_FOCUS) {
            if (isDpadDirection(keyCode)) {
                if (action == KeyEvent.ACTION_DOWN) {
                    if (keyCode == KeyEvent.KEYCODE_DPAD_UP && isTrappedOnHomeBar(true)) {
                        suppressedBarRescueKey = keyCode;
                        suppressedBarRescueUp = true;
                        return true;
                    }
                    if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN && isTrappedOnHomeBar(false)) {
                        suppressedBarRescueKey = keyCode;
                        suppressedBarRescueUp = false;
                        return true;
                    }
                    nativeDpadHeld = true;
                    scheduleNativeFocusSync();
                    handler.removeCallbacks(nativeHoldSyncTicker);
                    handler.postDelayed(nativeHoldSyncTicker, 160L);
                } else if (action == KeyEvent.ACTION_UP) {
                    if (suppressedBarRescueKey == keyCode) {
                        final boolean upward = suppressedBarRescueUp;
                        suppressedBarRescueKey = 0;
                        hasNativeFocus = false;
                        if (overlayView != null) {
                            overlayView.invalidate();
                        }
                        showHud("🟨 已回到节目列表，按方向键选择海报");
                        // Dispatch micro-swipe AFTER ACTION_UP settles so InputFilter never cancels the gesture
                        handler.postDelayed(() -> dispatchPosterFocusRescueSwipe(upward), 70L);
                        return true;
                    }
                    nativeDpadHeld = false;
                    handler.removeCallbacks(nativeHoldSyncTicker);
                    scheduleNativeFocusSync();
                }
            } else if (isConfirmKey(keyCode)) {
                scheduleNativeFocusSync();
            }
            return false;
        }

        // ------------------------------------------------------------------
        // MODE_PLAYER_PROMPT ("还在吗？" Interrupter / PostPlay / Dialog inside PlayerActivity)
        // ------------------------------------------------------------------
        if (currentMode == MODE_PLAYER_PROMPT) {
            if (isDpadDirection(keyCode) || isConfirmKey(keyCode)) {
                if (action == KeyEvent.ACTION_DOWN) {
                    handlePlayerPromptKey(keyCode);
                }
                return true;
            }
            return false;
        }

        // ------------------------------------------------------------------
        // MODE_PLAYBACK (Active Fullscreen Video Player)
        // ------------------------------------------------------------------
        if (currentMode == MODE_PLAYBACK) {
            if (isDpadDirection(keyCode) || isConfirmKey(keyCode)) {
                if (action == KeyEvent.ACTION_DOWN) {
                    // Check if "还在吗？" Interrupter or another interactive prompt is blocking playback!
                    List<Rect> promptBtns = findActivePlayerPromptButtons();
                    if (!promptBtns.isEmpty()) {
                        promptButtonRects.clear();
                        promptButtonRects.addAll(promptBtns);
                        promptFocusIdx = 0;
                        if (isConfirmKey(keyCode)) {
                            // Pressing OK directly on "还在吗？" immediately clicks the top primary option ("继续观看")!
                            Rect first = promptButtonRects.get(0);
                            promptButtonRects.clear();
                            dispatchTap(first.exactCenterX(), first.exactCenterY());
                            showHud("▶ 已确认继续观看");
                        } else {
                            // Pressing any direction key illuminates the Neon-Gold selection box on the prompt buttons
                            currentMode = MODE_PLAYER_PROMPT;
                            showHud("🟨 已选中弹窗选项：上下键切换（继续观看/从头播放/停止播放）· OK确认");
                            if (overlayView != null) {
                                overlayView.invalidate();
                            }
                        }
                        return true;
                    }

                    if (isConfirmKey(keyCode)) {
                        togglePlayPauseMediaKey();
                    } else {
                        handlePlaybackDirection(keyCode);
                    }
                }
                return true;
            }
            return false;
        }

        // ------------------------------------------------------------------
        // MODE_FREE_CURSOR & MODE_SUBTITLE_OVERLAY
        // ------------------------------------------------------------------
        if (isDpadDirection(keyCode)) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (heldDpadKey != keyCode) {
                    heldDpadKey = keyCode;
                    holdTicks = 0;
                    handler.removeCallbacks(cursorMoveTicker);
                    cursorMoveTicker.run();
                }
            } else if (action == KeyEvent.ACTION_UP) {
                if (heldDpadKey == keyCode) {
                    heldDpadKey = 0;
                    handler.removeCallbacks(cursorMoveTicker);
                }
            }
            return true;
        }

        if (isConfirmKey(keyCode)) {
            if (action == KeyEvent.ACTION_DOWN) {
                if (currentMode == MODE_FREE_CURSOR) {
                    dispatchTap(cursorX, cursorY);
                } else if (currentMode == MODE_SUBTITLE_OVERLAY) {
                    dispatchTap(cursorX, cursorY);
                    if (cursorX >= screenW * 0.86f && cursorY >= screenH * 0.89f) {
                        handler.postDelayed(() -> {
                            currentMode = MODE_PLAYBACK;
                            showHud("✅ 已返回观影按键模式");
                        }, 220L);
                    }
                }
            }
            return true;
        }

        return false;
    }

    private static boolean isConfirmKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER;
    }

    @Override
    public void onInterrupt() {
        heldDpadKey = 0;
        nativeDpadHeld = false;
        suppressedBarRescueKey = 0;
        handler.removeCallbacks(menuLongPressTask);
        handler.removeCallbacks(cursorMoveTicker);
        handler.removeCallbacks(nativeHoldSyncTicker);
    }

    @Override
    public boolean onUnbind(Intent intent) {
        serviceConnected = false;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        serviceConnected = false;
        handler.removeCallbacksAndMessages(null);
        if (overlayAdded && windowManager != null && overlayView != null) {
            try {
                windowManager.removeView(overlayView);
            } catch (Throwable ignored) {
            }
            overlayAdded = false;
        }
        super.onDestroy();
    }

    // =========================================================================
    // BUG 2 FIX: Rescue Home Focus Trapped Between Top Menu & Bottom Menu
    // =========================================================================

    private void rescueHomeFocusIfTrappedOnTabBar() {
        if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS || inPlayerActivity) {
            return;
        }
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return;
        }
        try {
            AccessibilityNodeInfo focused = findActualFocusedNode(root);
            if (focused == null) {
                return;
            }
            String id = focused.getViewIdResourceName();
            focused.recycle();

            // When returning from Details to Home, Netflix dumps focus onto tab_bar_item_Home
            // (trapping FocusFinder between Top Bar and Bottom Bar over overlapping ComposeView).
            // A 44px micro-swipe on lolomo_scrollable_column clears the stuck bar focus so the
            // very next D-pad press enters the PinotUIEntity poster grid directly!
            if (id != null && id.contains("tab_bar_item_Home")
                    && hasNodeIdBounded(root, "lolomo_scrollable_column", 0, new int[]{80})) {
                hasNativeFocus = false;
                if (overlayView != null) {
                    overlayView.invalidate();
                }
                dispatchPosterFocusRescueSwipe(true);
            }
        } finally {
            root.recycle();
        }
    }

    private boolean isTrappedOnHomeBar(boolean pressingUp) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return false;
        }
        try {
            AccessibilityNodeInfo focused = findActualFocusedNode(root);
            if (focused == null) {
                return false;
            }
            String id = focused.getViewIdResourceName();
            Rect curRect = new Rect();
            focused.getBoundsInScreen(curRect);
            focused.recycle();

            boolean onBottomBar = (id != null && id.contains("tab_bar_item"))
                    || curRect.top >= screenH * 0.86f;
            boolean onTopBar = (id != null && id.contains("content_bar_chip"))
                    || (curRect.bottom <= screenH * 0.19f && curRect.height() < 160);

            if ((pressingUp && onBottomBar) || (!pressingUp && onTopBar)) {
                return hasNodeIdBounded(root, "lolomo_scrollable_column", 0, new int[]{80});
            }
            return false;
        } finally {
            root.recycle();
        }
    }

    private void dispatchPosterFocusRescueSwipe(boolean upward) {
        float x = screenW * 0.5f;
        // 140px over 160ms reliably exceeds Android/Compose touchSlop on 240dpi to engage lolomo_scrollable_column
        // and clear stuck Android FocusFinder state on the sibling top/bottom bar ComposeViews.
        float startY = upward ? screenH * 0.56f : screenH * 0.43f;
        float endY = upward ? screenH * 0.43f : screenH * 0.56f;
        Path p = new Path();
        p.moveTo(x, startY);
        p.lineTo(x, endY);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(p, 0L, 160L);
        dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }

    // =========================================================================
    // BUG 1 FIX: Detect & Control "Are you still watching?" (Interrupter) Prompts
    // =========================================================================

    private List<Rect> findActivePlayerPromptButtons() {
        List<Rect> results = new ArrayList<>();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return results;
        }
        try {
            int[] budget = new int[]{65};
            List<Rect> interrupterBtns = new ArrayList<>();
            List<Rect> genericPromptBtns = new ArrayList<>();
            collectPlayerPromptButtons(root, 0, budget, interrupterBtns, genericPromptBtns);
            results.addAll(!interrupterBtns.isEmpty() ? interrupterBtns : genericPromptBtns);
            Collections.sort(results, (a, b) -> {
                if (Math.abs(a.top - b.top) > 20) {
                    return Integer.compare(a.top, b.top);
                }
                return Integer.compare(a.left, b.left);
            });
        } finally {
            root.recycle();
        }
        return results;
    }

    private void collectPlayerPromptButtons(AccessibilityNodeInfo node, int depth, int[] budget,
                                            List<Rect> interrupterBtns, List<Rect> genericBtns) {
        if (node == null || depth > 12 || budget[0] <= 0) {
            return;
        }
        budget[0]--;
        String id = node.getViewIdResourceName();
        if (id != null && id.toLowerCase().contains("interrupter") && id.toLowerCase().contains("button")) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() >= 40 && r.height() >= 30 && r.width() < screenW - 40) {
                interrupterBtns.add(r);
                return;
            }
        }

        CharSequence txtCs = node.getText();
        String txt = txtCs != null ? txtCs.toString().trim() : "";
        CharSequence descCs = node.getContentDescription();
        String desc = descCs != null ? descCs.toString().trim() : "";

        if (matchesPlayerPromptLabel(txt) || matchesPlayerPromptLabel(desc)) {
            Rect r = new Rect();
            // Prefer clickable parent container's full button bounds when the matched node is an inner TextView
            AccessibilityNodeInfo parent = node.getParent();
            if (!node.isClickable() && parent != null && parent.isClickable()) {
                parent.getBoundsInScreen(r);
            } else {
                node.getBoundsInScreen(r);
            }
            if (parent != null) {
                parent.recycle();
            }
            if (r.width() >= 40 && r.height() >= 30 && r.width() < screenW - 40) {
                addRectIfDistinct(genericBtns, r);
            }
        }

        int count = Math.min(node.getChildCount(), 16);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                collectPlayerPromptButtons(child, depth + 1, budget, interrupterBtns, genericBtns);
                child.recycle();
            }
        }
    }

    private static boolean matchesPlayerPromptLabel(String s) {
        if (s == null || s.isEmpty()) {
            return false;
        }
        return "继续观看".equals(s)
                || "从头播放".equals(s)
                || "停止播放".equals(s)
                || "返回浏览".equals(s)
                || "重试".equals(s)
                || "确定".equals(s)
                || "Continue Watching".equalsIgnoreCase(s)
                || "Play from Beginning".equalsIgnoreCase(s)
                || "Stop Watching".equalsIgnoreCase(s)
                || "Back to Browse".equalsIgnoreCase(s)
                || "Retry".equalsIgnoreCase(s);
    }

    private static void addRectIfDistinct(List<Rect> list, Rect r) {
        for (Rect existing : list) {
            if (Math.abs(existing.centerX() - r.centerX()) < 24 && Math.abs(existing.centerY() - r.centerY()) < 24) {
                return;
            }
        }
        list.add(r);
    }

    private void handlePlayerPromptKey(int keyCode) {
        // Re-validate live prompt buttons in case the prompt dismissed on its own
        List<Rect> fresh = findActivePlayerPromptButtons();
        if (fresh.isEmpty()) {
            promptButtonRects.clear();
            currentMode = MODE_PLAYBACK;
            if (overlayView != null) {
                overlayView.invalidate();
            }
            if (isConfirmKey(keyCode)) {
                togglePlayPauseMediaKey();
            } else {
                handlePlaybackDirection(keyCode);
            }
            return;
        }
        promptButtonRects.clear();
        promptButtonRects.addAll(fresh);
        int size = promptButtonRects.size();
        if (promptFocusIdx < 0 || promptFocusIdx >= size) {
            promptFocusIdx = 0;
        }

        if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            promptFocusIdx = (promptFocusIdx + 1) % size;
            if (overlayView != null) {
                overlayView.invalidate();
            }
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP || keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            promptFocusIdx = (promptFocusIdx - 1 + size) % size;
            if (overlayView != null) {
                overlayView.invalidate();
            }
        } else if (isConfirmKey(keyCode)) {
            Rect target = promptButtonRects.get(promptFocusIdx);
            promptButtonRects.clear();
            currentMode = MODE_PLAYBACK;
            if (overlayView != null) {
                overlayView.invalidate();
            }
            dispatchTap(target.exactCenterX(), target.exactCenterY());
            showHud("✅ 已确认所选操作");
        }
    }

    // =========================================================================
    // Menu / Playback / Subtitle / Episode Actions
    // =========================================================================

    private void handleShortMenuPress() {
        heldDpadKey = 0;
        nativeDpadHeld = false;
        handler.removeCallbacks(cursorMoveTicker);
        handler.removeCallbacks(nativeHoldSyncTicker);

        if (currentMode == MODE_PLAYBACK) {
            // If an Interrupter / PostPlay prompt is up, open free cursor instead of subtitle picker
            List<Rect> promptBtns = findActivePlayerPromptButtons();
            if (!promptBtns.isEmpty()) {
                promptButtonRects.clear();
                promptButtonRects.addAll(promptBtns);
                promptFocusIdx = 0;
                currentMode = MODE_PLAYER_PROMPT;
                showHud("🟨 已锁定弹窗按钮：上下键切换 · OK确认");
                if (overlayView != null) {
                    overlayView.invalidate();
                }
                return;
            }
            openSubtitleOverlayFromPlayback();
        } else if (currentMode == MODE_PLAYER_PROMPT) {
            promptButtonRects.clear();
            currentMode = MODE_FREE_CURSOR;
            cursorX = screenW * 0.5f;
            cursorY = screenH * 0.5f;
            showHud("🎯 已切为自由飞鼠准星 (方向键移动 · OK点击 · 再按菜单键回观影)");
            if (overlayView != null) {
                overlayView.invalidate();
            }
        } else if (currentMode == MODE_SUBTITLE_OVERLAY) {
            applySubtitleAndReturnToPlayback();
        } else if (currentMode == MODE_NATIVE_FOCUS) {
            if (inPlayerActivity) {
                currentMode = MODE_PLAYBACK;
                showHud("🎬 已切换为观影按键模式");
            } else {
                currentMode = MODE_FREE_CURSOR;
                if (!hasNativeFocus) {
                    cursorX = screenW * 0.5f;
                    cursorY = screenH * 0.5f;
                }
                showHud("🎯 已切为自由飞鼠准星 (方向键自由移动 · OK点击 · 再按菜单键回卡片吸附框)");
                if (overlayView != null) {
                    overlayView.invalidate();
                }
            }
        } else {
            // MODE_FREE_CURSOR -> back to MODE_PLAYBACK (if in player) or MODE_NATIVE_FOCUS (if browsing)
            if (inPlayerActivity) {
                currentMode = MODE_PLAYBACK;
                showHud("🎬 已恢复观影按键模式");
            } else {
                currentMode = MODE_NATIVE_FOCUS;
                scheduleNativeFocusSync();
                showHud("🟨 已切回智能卡片焦点框模式 (跟随遥控器选中项自动高亮)");
            }
            if (overlayView != null) {
                overlayView.invalidate();
            }
        }
    }

    private void togglePlayPauseMediaKey() {
        if (audioManager != null) {
            long now = SystemClock.uptimeMillis();
            KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0);
            KeyEvent up = new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0);
            audioManager.dispatchMediaKeyEvent(down);
            audioManager.dispatchMediaKeyEvent(up);
            showHud("⏯ 暂停 / 播放");
        } else {
            dispatchTap(screenW * 0.5f, screenH * 0.5f);
            showHud("⏯ 暂停 / 播放");
        }
    }

    private void handlePlaybackDirection(int keyCode) {
        if (keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
            Rect btn = findNodeBoundsByIdOrDesc("backwardSeekButtonTestTag", "后退 10 秒", "Rewind");
            if (btn != null) {
                dispatchTap(btn.exactCenterX(), btn.exactCenterY());
            } else {
                dispatchDoubleTap(screenW * 0.22f, screenH * 0.5f);
            }
            showHud("⏪ 快退 10 秒");
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
            Rect btn = findNodeBoundsByIdOrDesc("forwardSeekButtonTestTag", "快进 10 秒", "Fast forward");
            if (btn != null) {
                dispatchTap(btn.exactCenterX(), btn.exactCenterY());
            } else {
                dispatchDoubleTap(screenW * 0.78f, screenH * 0.5f);
            }
            showHud("⏩ 快进 10 秒");
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_DOWN) {
            triggerNextEpisode();
        } else if (keyCode == KeyEvent.KEYCODE_DPAD_UP) {
            triggerPreviousEpisode();
        }
    }

    private void openSubtitleOverlayFromPlayback() {
        showHud("💬 正在打开字幕切换面板...");
        Rect subBtn = findNodeBoundsByIdOrDesc("audioAndSubtitlesButtonTestTag", "音频和字幕", "Audio");
        if (subBtn != null) {
            dispatchTap(subBtn.exactCenterX(), subBtn.exactCenterY());
            enterSubtitleCursorDelayed(320L);
            return;
        }
        dispatchTap(screenW * 0.16f, screenH * 0.28f);
        handler.postDelayed(() -> {
            Rect wokenBtn = findNodeBoundsByIdOrDesc("audioAndSubtitlesButtonTestTag", "音频和字幕", "Audio");
            if (wokenBtn != null) {
                dispatchTap(wokenBtn.exactCenterX(), wokenBtn.exactCenterY());
                enterSubtitleCursorDelayed(340L);
            } else {
                // Emergency fallback: if OSD did not appear (e.g. an unknown dialog is blocking player),
                // give the user a movable free cursor right away so they are never stuck!
                currentMode = MODE_FREE_CURSOR;
                cursorX = screenW * 0.5f;
                cursorY = screenH * 0.5f;
                showHud("🎯 当前页面无字幕栏，已切出自由飞鼠准星（OK点击 · 再按菜单键回观影）");
                if (overlayView != null) {
                    overlayView.invalidate();
                }
            }
        }, 360L);
    }

    private void enterSubtitleCursorDelayed(long delayMs) {
        handler.postDelayed(() -> {
            currentMode = MODE_SUBTITLE_OVERLAY;
            cursorX = screenW * 0.635f;
            cursorY = screenH * 0.23f;
            showHud("💬 方向键移动准星选字幕 + OK勾选 · 再按一次【菜单键】自动点“应用”");
            if (overlayView != null) {
                overlayView.invalidate();
            }
        }, delayMs);
    }

    private void applySubtitleAndReturnToPlayback() {
        Rect applyBtn = findNodeBoundsByText("应用", "Apply");
        if (applyBtn != null) {
            dispatchTap(applyBtn.exactCenterX(), applyBtn.exactCenterY());
        } else {
            dispatchTap(screenW * 0.956f, screenH * 0.944f);
        }
        currentMode = MODE_PLAYBACK;
        showHud("✅ 字幕已应用，恢复观影模式");
        if (overlayView != null) {
            overlayView.invalidate();
        }
    }

    private void triggerNextEpisode() {
        Rect nextBtn = findNodeBoundsByIdOrDesc("nextEpisodeButtonTestTag", "播放下一集", "Next Episode");
        if (nextBtn != null) {
            showHud("⏭ 正在切换下一集...");
            dispatchTap(nextBtn.exactCenterX(), nextBtn.exactCenterY());
            return;
        }
        showHud("⏭ 正在切换下一集...");
        dispatchTap(screenW * 0.16f, screenH * 0.28f);
        handler.postDelayed(() -> {
            Rect wokenNext = findNodeBoundsByIdOrDesc("nextEpisodeButtonTestTag", "播放下一集", "Next Episode");
            if (wokenNext != null) {
                dispatchTap(wokenNext.exactCenterX(), wokenNext.exactCenterY());
            } else {
                Rect subBtn = findNodeBoundsByIdOrDesc("audioAndSubtitlesButtonTestTag", "音频和字幕", "Audio");
                if (subBtn != null) {
                    showHud("⏭ 当前已是最后一集（或单部电影无下一集）");
                    dispatchTap(screenW * 0.16f, screenH * 0.28f);
                } else {
                    dispatchTap(screenW * 0.858f, screenH * 0.953f);
                }
            }
        }, 360L);
    }

    private void triggerPreviousEpisode() {
        Rect epBtn = findNodeBoundsByIdOrDesc("episodesButtonTestTag", "更改剧集", "Episodes");
        if (epBtn != null) {
            showHud("⏮ 正在定位上一集...");
            dispatchTap(epBtn.exactCenterX(), epBtn.exactCenterY());
            handler.postDelayed(() -> selectPreviousEpisodeInDrawer(true), 680L);
            return;
        }
        showHud("⏮ 正在定位上一集...");
        dispatchTap(screenW * 0.16f, screenH * 0.28f);
        handler.postDelayed(() -> {
            Rect wokenEp = findNodeBoundsByIdOrDesc("episodesButtonTestTag", "更改剧集", "Episodes");
            if (wokenEp != null) {
                dispatchTap(wokenEp.exactCenterX(), wokenEp.exactCenterY());
                handler.postDelayed(() -> selectPreviousEpisodeInDrawer(true), 680L);
            } else {
                Rect subBtn = findNodeBoundsByIdOrDesc("audioAndSubtitlesButtonTestTag", "音频和字幕", "Audio");
                if (subBtn != null) {
                    showHud("🎬 当前为单部电影，无上一集");
                    dispatchTap(screenW * 0.16f, screenH * 0.28f);
                } else {
                    dispatchTap(screenW * 0.490f, screenH * 0.953f);
                    handler.postDelayed(() -> selectPreviousEpisodeInDrawer(true), 680L);
                }
            }
        }, 360L);
    }

    private void selectPreviousEpisodeInDrawer(boolean allowScrollRetry) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return;
        }
        try {
            int[] budget = new int[]{60};
            AccessibilityNodeInfo list = findEpisodeListNode(root, 0, budget);
            if (list == null || list.getChildCount() == 0) {
                return;
            }
            int count = list.getChildCount();
            int currentIdx = -1;
            for (int i = 0; i < count; i++) {
                AccessibilityNodeInfo card = list.getChild(i);
                if (card == null) {
                    continue;
                }
                boolean hasPlayBadge = hasPlayEpisodeDescendant(card, 0);
                card.recycle();
                if (!hasPlayBadge) {
                    currentIdx = i;
                    break;
                }
            }

            if (currentIdx > 0) {
                AccessibilityNodeInfo prevCard = list.getChild(currentIdx - 1);
                if (prevCard != null) {
                    Rect target = findEpisodePlayThumbBounds(prevCard);
                    prevCard.recycle();
                    dispatchTap(target.exactCenterX(), target.exactCenterY());
                    showHud("⏮ 已为您切换至上一集");
                }
            } else if (currentIdx == 0) {
                AccessibilityNodeInfo firstCard = list.getChild(0);
                boolean isFirstEpisode = firstCard != null && isEpisodeNumberOne(firstCard, 0);
                if (firstCard != null) {
                    firstCard.recycle();
                }
                if (isFirstEpisode) {
                    showHud("⏮ 当前已是本季第 1 集");
                    performGlobalAction(GLOBAL_ACTION_BACK);
                } else if (allowScrollRetry) {
                    scrollHorizontal(true);
                    handler.postDelayed(() -> selectPreviousEpisodeInDrawer(false), 480L);
                }
            } else {
                currentMode = MODE_SUBTITLE_OVERLAY;
                cursorX = screenW * 0.25f;
                cursorY = screenH * 0.24f;
                showHud("⏮ 请用黄色准星点击要播放的集数（按返回键回观影）");
            }
            list.recycle();
        } finally {
            root.recycle();
        }
    }

    private boolean hasNodeIdBounded(AccessibilityNodeInfo node, String targetId, int depth, int[] budget) {
        if (node == null || depth > 9 || budget[0] <= 0) {
            return false;
        }
        budget[0]--;
        String id = node.getViewIdResourceName();
        if (id != null && id.contains(targetId)) {
            return true;
        }
        int count = Math.min(node.getChildCount(), 10);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                boolean ok = hasNodeIdBounded(child, targetId, depth + 1, budget);
                child.recycle();
                if (ok) {
                    return true;
                }
            }
        }
        return false;
    }

    private AccessibilityNodeInfo findEpisodeListNode(AccessibilityNodeInfo node, int depth, int[] budget) {
        if (node == null || depth > 7 || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        String id = node.getViewIdResourceName();
        if ("android:id/list".equals(id)) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = Math.min(node.getChildCount(), 12);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo found = findEpisodeListNode(child, depth + 1, budget);
                child.recycle();
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private boolean hasPlayEpisodeDescendant(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 5) {
            return false;
        }
        CharSequence descCs = node.getContentDescription();
        if (descCs != null) {
            String d = descCs.toString();
            if ("播放剧集".equals(d) || "Play Episode".equalsIgnoreCase(d) || "Play".equalsIgnoreCase(d)) {
                return true;
            }
        }
        int count = Math.min(node.getChildCount(), 10);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                boolean found = hasPlayEpisodeDescendant(child, depth + 1);
                child.recycle();
                if (found) {
                    return true;
                }
            }
        }
        return false;
    }

    private boolean isEpisodeNumberOne(AccessibilityNodeInfo node, int depth) {
        if (node == null || depth > 5) {
            return false;
        }
        CharSequence txtCs = node.getText();
        if (txtCs != null) {
            String t = txtCs.toString().trim();
            if (t.startsWith("1，") || t.startsWith("1.") || t.startsWith("1 ")) {
                return true;
            }
        }
        CharSequence descCs = node.getContentDescription();
        if (descCs != null && depth == 0) {
            String d = descCs.toString().trim();
            if (d.startsWith("第 1 集") || d.startsWith("Episode 1:")) {
                return true;
            }
        }
        int count = Math.min(node.getChildCount(), 10);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                boolean one = isEpisodeNumberOne(child, depth + 1);
                child.recycle();
                if (one) {
                    return true;
                }
            }
        }
        return false;
    }

    private Rect findEpisodePlayThumbBounds(AccessibilityNodeInfo card) {
        Rect cardRect = new Rect();
        card.getBoundsInScreen(cardRect);
        int count = Math.min(card.getChildCount(), 10);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = card.getChild(i);
            if (child == null) {
                continue;
            }
            Rect r = new Rect();
            child.getBoundsInScreen(r);
            boolean clickable = child.isClickable();
            CharSequence desc = child.getContentDescription();
            boolean isDownload = desc != null && (desc.toString().contains("下载") || desc.toString().contains("Download"));
            child.recycle();
            if (clickable && !isDownload && r.width() > 150 && r.bottom <= screenH * 0.45f) {
                return r;
            }
        }
        return new Rect(cardRect.left + 40, cardRect.top + 40, cardRect.right - 40, cardRect.top + 260);
    }

    private Rect findNodeBoundsByIdOrDesc(String idToken, String descZh, String descEn) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return null;
        }
        try {
            int[] budget = new int[]{65};
            return searchBoundsByIdOrDesc(root, idToken, descZh, descEn, 0, budget);
        } finally {
            root.recycle();
        }
    }

    private Rect searchBoundsByIdOrDesc(AccessibilityNodeInfo node, String idToken, String descZh, String descEn,
                                        int depth, int[] budget) {
        if (node == null || depth > 11 || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        String id = node.getViewIdResourceName();
        CharSequence descCs = node.getContentDescription();
        String desc = descCs != null ? descCs.toString() : "";
        CharSequence txtCs = node.getText();
        String txt = txtCs != null ? txtCs.toString() : "";

        if ((id != null && id.contains(idToken))
                || (!descZh.isEmpty() && (desc.contains(descZh) || txt.contains(descZh)))
                || (!descEn.isEmpty() && (desc.contains(descEn) || txt.contains(descEn)))) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() > 10 && r.height() > 10 && r.width() < screenW) {
                return r;
            }
        }
        int count = Math.min(node.getChildCount(), 14);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                Rect found = searchBoundsByIdOrDesc(child, idToken, descZh, descEn, depth + 1, budget);
                child.recycle();
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private Rect findNodeBoundsByText(String textZh, String textEn) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return null;
        }
        try {
            int[] budget = new int[]{85};
            return searchBoundsByText(root, textZh, textEn, 0, budget);
        } finally {
            root.recycle();
        }
    }

    private Rect searchBoundsByText(AccessibilityNodeInfo node, String textZh, String textEn,
                                    int depth, int[] budget) {
        if (node == null || depth > 11 || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        CharSequence txtCs = node.getText();
        String txt = txtCs != null ? txtCs.toString().trim() : "";
        if (textZh.equals(txt) || textEn.equalsIgnoreCase(txt)) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            if (r.width() > 10 && r.height() > 10) {
                return r;
            }
        }
        int count = Math.min(node.getChildCount(), 16);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                Rect found = searchBoundsByText(child, textZh, textEn, depth + 1, budget);
                child.recycle();
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private void injectSearchQueryBounded(String query) {
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) {
            return;
        }
        try {
            int[] budget = new int[]{60};
            AccessibilityNodeInfo edit = findEditTextBounded(root, 0, budget);
            if (edit != null) {
                Bundle args = new Bundle();
                args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query);
                edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                edit.recycle();
                showHud("🔍 已填入搜索词: " + query);
            }
        } finally {
            root.recycle();
        }
    }

    private AccessibilityNodeInfo findEditTextBounded(AccessibilityNodeInfo node, int depth, int[] budget) {
        if (node == null || depth > 7 || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        CharSequence cls = node.getClassName();
        if (cls != null && cls.toString().contains("EditText")) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = Math.min(node.getChildCount(), 12);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                AccessibilityNodeInfo found = findEditTextBounded(child, depth + 1, budget);
                child.recycle();
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    private void openCompanionSearch() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        intent.putExtra(MainActivity.EXTRA_OPEN_SEARCH, true);
        startActivity(intent);
    }

    private void dispatchTap(float x, float y) {
        float cx = Math.max(6f, Math.min(screenW - 6f, x));
        float cy = Math.max(6f, Math.min(screenH - 6f, y));
        Path p = new Path();
        p.moveTo(cx, cy);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(p, 0L, 45L);
        dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }

    private void dispatchDoubleTap(float x, float y) {
        dispatchTap(x, y);
        handler.postDelayed(() -> dispatchTap(x, y), 95L);
    }

    private void scrollScreenAtX(float x, boolean down) {
        float swipeX = Math.max(120f, Math.min(screenW - 120f, x));
        float startY = down ? screenH * 0.76f : screenH * 0.24f;
        float endY = down ? screenH * 0.24f : screenH * 0.76f;
        Path p = new Path();
        p.moveTo(swipeX, startY);
        p.lineTo(swipeX, endY);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(p, 0L, 220L);
        dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }

    private void scrollHorizontal(boolean revealLeft) {
        float startX = revealLeft ? screenW * 0.24f : screenW * 0.76f;
        float endX = revealLeft ? screenW * 0.78f : screenW * 0.22f;
        float y = screenH * 0.25f;
        Path p = new Path();
        p.moveTo(startX, y);
        p.lineTo(endX, y);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(p, 0L, 240L);
        dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }

    private static boolean isDpadDirection(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT;
    }

    private void showHud(String msg) {
        hudText = msg;
        hudExpireAt = SystemClock.uptimeMillis() + 3600L;
        handler.removeCallbacks(hideHudTask);
        handler.postDelayed(hideHudTask, 3700L);
        if (overlayView != null) {
            overlayView.invalidate();
        }
    }

    private void syncRemoteKeyPrefs() {
        File f = VpnConfigManager.getPrefsFile(this);
        long ino = -1L;
        long mtime = -1L;
        long size = -1L;
        try {
            StructStat st = Os.stat(f.getAbsolutePath());
            ino = st.st_ino;
            mtime = st.st_mtime;
            size = st.st_size;
        } catch (Throwable ignored) {
            if (!f.exists()) {
                return;
            }
            mtime = f.lastModified();
            size = f.length();
        }
        // O(1) stat(2) fast path: atomic renameTo() in saveProps() guarantees a new inode on every write
        if (ino == lastPrefsInode && mtime == lastPrefsMtime && size == lastPrefsSize) {
            return;
        }
        lastPrefsInode = ino;
        lastPrefsMtime = mtime;
        lastPrefsSize = size;

        Properties p = VpnConfigManager.loadProps(f);
        long ver = 0L;
        try {
            ver = Long.parseLong(p.getProperty("prefs_ver", "0"));
        } catch (NumberFormatException ignored) {
        }
        if (ver != lastPrefsVersion) {
            lastPrefsVersion = ver;
            actionKeyCode = VpnConfigManager.extractRemoteActionKey(p);
            searchKeyCode = VpnConfigManager.extractRemoteSearchKey(p);
        }
    }

    private void updateScreenMetrics() {
        if (windowManager != null && windowManager.getDefaultDisplay() != null) {
            android.graphics.Point pt = new android.graphics.Point();
            windowManager.getDefaultDisplay().getRealSize(pt);
            if (pt.x > 0 && pt.y > 0) {
                screenW = pt.x;
                screenH = pt.y;
            }
        }
    }

    private static int buildOverlayFlags(boolean keepScreenOn) {
        int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
        if (keepScreenOn) {
            flags |= WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON;
        }
        return flags;
    }

    private void syncKeepScreenOn() {
        if (!overlayAdded || windowManager == null || overlayView == null || overlayParams == null) {
            return;
        }
        overlayView.setKeepScreenOn(netflixForeground);
        int desiredFlags = buildOverlayFlags(netflixForeground);
        if (overlayParams.flags != desiredFlags) {
            overlayParams.flags = desiredFlags;
            try {
                windowManager.updateViewLayout(overlayView, overlayParams);
            } catch (Throwable ignored) {
            }
        }
    }

    private void ensureOverlay() {
        if (overlayAdded || windowManager == null) {
            return;
        }
        overlayView = new OverlayView(this);
        overlayView.setKeepScreenOn(netflixForeground);
        overlayParams = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                buildOverlayFlags(netflixForeground),
                PixelFormat.TRANSLUCENT
        );
        overlayParams.gravity = Gravity.TOP | Gravity.START;
        try {
            windowManager.addView(overlayView, overlayParams);
            overlayAdded = true;
        } catch (Throwable ignored) {
        }
    }

    private final class OverlayView extends View {
        private final Paint boxTintPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint nativeOuterShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint nativeGoldBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint nativeInnerWhitePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint shadowBracketPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint goldBracketPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint reticleShadowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint reticleGoldPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint centerWhitePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hudBg = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hudBorder = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint hudTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF tmpRect = new RectF();
        private final RectF promptDrawRect = new RectF();
        private final Path bracketPath = new Path();

        OverlayView(Context context) {
            super(context);
            boxTintPaint.setStyle(Paint.Style.FILL);
            boxTintPaint.setColor(Color.argb(40, 255, 214, 0));

            nativeOuterShadowPaint.setStyle(Paint.Style.STROKE);
            nativeOuterShadowPaint.setStrokeWidth(11f);
            nativeOuterShadowPaint.setColor(Color.argb(225, 0, 0, 0));

            nativeGoldBorderPaint.setStyle(Paint.Style.STROKE);
            nativeGoldBorderPaint.setStrokeWidth(5.5f);
            nativeGoldBorderPaint.setColor(Color.parseColor("#FFD600"));

            nativeInnerWhitePaint.setStyle(Paint.Style.STROKE);
            nativeInnerWhitePaint.setStrokeWidth(2f);
            nativeInnerWhitePaint.setColor(Color.argb(220, 255, 255, 255));

            shadowBracketPaint.setStyle(Paint.Style.STROKE);
            shadowBracketPaint.setStrokeWidth(9f);
            shadowBracketPaint.setStrokeCap(Paint.Cap.ROUND);
            shadowBracketPaint.setStrokeJoin(Paint.Join.ROUND);
            shadowBracketPaint.setColor(Color.argb(220, 0, 0, 0));

            goldBracketPaint.setStyle(Paint.Style.STROKE);
            goldBracketPaint.setStrokeWidth(5f);
            goldBracketPaint.setStrokeCap(Paint.Cap.ROUND);
            goldBracketPaint.setStrokeJoin(Paint.Join.ROUND);
            goldBracketPaint.setColor(Color.parseColor("#FFD600"));

            reticleShadowPaint.setStyle(Paint.Style.STROKE);
            reticleShadowPaint.setStrokeWidth(7f);
            reticleShadowPaint.setStrokeCap(Paint.Cap.ROUND);
            reticleShadowPaint.setColor(Color.argb(230, 0, 0, 0));

            reticleGoldPaint.setStyle(Paint.Style.STROKE);
            reticleGoldPaint.setStrokeWidth(3.5f);
            reticleGoldPaint.setStrokeCap(Paint.Cap.ROUND);
            reticleGoldPaint.setColor(Color.parseColor("#FFD600"));

            centerWhitePaint.setStyle(Paint.Style.FILL);
            centerWhitePaint.setColor(Color.WHITE);

            hudBg.setStyle(Paint.Style.FILL);
            hudBg.setColor(Color.argb(230, 14, 16, 24));

            hudBorder.setStyle(Paint.Style.STROKE);
            hudBorder.setStrokeWidth(3f);
            hudBorder.setColor(Color.parseColor("#FFD600"));

            hudTextPaint.setColor(Color.WHITE);
            hudTextPaint.setTextSize(23f);
            hudTextPaint.setFakeBoldText(true);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!netflixForeground) {
                return;
            }

            if (currentMode == MODE_NATIVE_FOCUS && hasNativeFocus) {
                drawSnappedNativeFocusFrame(canvas, nativeFocusRect);
            } else if (currentMode == MODE_PLAYER_PROMPT
                    && !promptButtonRects.isEmpty()
                    && promptFocusIdx >= 0
                    && promptFocusIdx < promptButtonRects.size()) {
                Rect r = promptButtonRects.get(promptFocusIdx);
                promptDrawRect.set(
                        Math.max(4f, r.left - 6f),
                        Math.max(4f, r.top - 6f),
                        Math.min(screenW - 4f, r.right + 6f),
                        Math.min(screenH - 4f, r.bottom + 6f)
                );
                drawSnappedNativeFocusFrame(canvas, promptDrawRect);
            } else if (isFreeCursorMode()) {
                drawFreeCursorReticle(canvas, cursorX, cursorY);
            }

            if (SystemClock.uptimeMillis() < hudExpireAt && hudText != null && !hudText.isEmpty()) {
                float textW = hudTextPaint.measureText(hudText);
                float padX = 22f;
                float boxW = textW + padX * 2f;
                float boxH = 48f;
                float left = Math.max(20f, screenW - boxW - 32f);
                float top = 24f;
                tmpRect.set(left, top, left + boxW, top + boxH);
                canvas.drawRoundRect(tmpRect, 12f, 12f, hudBg);
                canvas.drawRoundRect(tmpRect, 12f, 12f, hudBorder);
                canvas.drawText(hudText, left + padX, top + 32f, hudTextPaint);
            }
        }

        private void drawSnappedNativeFocusFrame(Canvas canvas, RectF rect) {
            float radius = 12f;
            canvas.drawRoundRect(rect, radius, radius, boxTintPaint);
            canvas.drawRoundRect(rect, radius, radius, nativeOuterShadowPaint);
            canvas.drawRoundRect(rect, radius, radius, nativeGoldBorderPaint);
            tmpRect.set(rect.left + 3f, rect.top + 3f, rect.right - 3f, rect.bottom - 3f);
            if (tmpRect.width() > 8f && tmpRect.height() > 8f) {
                canvas.drawRoundRect(tmpRect, Math.max(6f, radius - 3f), Math.max(6f, radius - 3f), nativeInnerWhitePaint);
            }
        }

        private void drawFreeCursorReticle(Canvas canvas, float cx, float cy) {
            float halfW = 72f;
            float halfH = 44f;
            float left = cx - halfW;
            float top = cy - halfH;
            float right = cx + halfW;
            float bottom = cy + halfH;
            float arm = 22f;

            tmpRect.set(left, top, right, bottom);
            canvas.drawRoundRect(tmpRect, 14f, 14f, boxTintPaint);

            bracketPath.reset();
            bracketPath.moveTo(left, top + arm);
            bracketPath.lineTo(left, top);
            bracketPath.lineTo(left + arm, top);
            bracketPath.moveTo(right - arm, top);
            bracketPath.lineTo(right, top);
            bracketPath.lineTo(right, top + arm);
            bracketPath.moveTo(right, bottom - arm);
            bracketPath.lineTo(right, bottom);
            bracketPath.lineTo(right - arm, bottom);
            bracketPath.moveTo(left + arm, bottom);
            bracketPath.lineTo(left, bottom);
            bracketPath.lineTo(left, bottom - arm);

            canvas.drawPath(bracketPath, shadowBracketPaint);
            canvas.drawPath(bracketPath, goldBracketPaint);

            float ringR = 16f;
            canvas.drawCircle(cx, cy, ringR, reticleShadowPaint);
            canvas.drawCircle(cx, cy, ringR, reticleGoldPaint);

            canvas.drawLine(cx - 25f, cy, cx - 19f, cy, reticleShadowPaint);
            canvas.drawLine(cx + 19f, cy, cx + 25f, cy, reticleShadowPaint);
            canvas.drawLine(cx, cy - 25f, cx, cy - 19f, reticleShadowPaint);
            canvas.drawLine(cx, cy + 19f, cx, cy + 25f, reticleShadowPaint);

            canvas.drawLine(cx - 25f, cy, cx - 19f, cy, reticleGoldPaint);
            canvas.drawLine(cx + 19f, cy, cx + 25f, cy, reticleGoldPaint);
            canvas.drawLine(cx, cy - 25f, cx, cy - 19f, reticleGoldPaint);
            canvas.drawLine(cx, cy + 19f, cx, cy + 25f, reticleGoldPaint);

            canvas.drawCircle(cx, cy, 7.5f, reticleShadowPaint);
            canvas.drawCircle(cx, cy, 5.5f, centerWhitePaint);
        }
    }
}
