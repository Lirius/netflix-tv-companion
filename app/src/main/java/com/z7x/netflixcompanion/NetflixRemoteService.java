package com.z7x.netflixcompanion;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.media.AudioManager;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.system.Os;
import android.system.StructStat;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * TV Remote Exoskeleton for Non-Certified Android TVs & Projectors (Android 8–14 + Netflix 9.x).
 *
 * Key architectural invariants:
 * 1) Multi-window foreground truth (`TYPE_APPLICATION` via `getWindows()`):
 *    Transient system overlays, Toasts (`android`), or projector OSDs (`com.xgimi.*`) NEVER
 *    flip `netflixForeground` to false or erase the Neon-Gold highlight frame.
 * 2) Deep, obfuscation-proof Jetpack Compose focus discovery (`MAX_TREE_DEPTH = 32`,
 *    `FOCUS_SEARCH_BUDGET = 1600`, `MAX_CHILDREN = 64`):
 *    Handles R8-obfuscated `ComposeView` hosts (`o.aUI`) and large multi-row semantics trees
 *    after repeated Show Details transitions without ever starving node budget.
 * 3) Deterministic Top/Bottom Bar escape & Details->Back poster restoration:
 *    Pressing UP from Bottom Bar (`tab_bar_item_*`), DOWN from Top Genre Chips (`content_bar_*`),
 *    or returning via BACK from Show Details directly focuses the target middle-band poster/CTA
 *    via `ACTION_FOCUS` (with verified cross-ComposeView micro-swipe + re-focus fallback if needed),
 *    preserving a visible, actionable Neon-Gold highlight frame at all times.
 */
public class NetflixRemoteService extends AccessibilityService {
    private static final String NETFLIX_PKG = VpnConfigManager.NETFLIX_PKG;

    public static final int MODE_NATIVE_FOCUS = 0;
    public static final int MODE_FREE_CURSOR = 1;
    public static final int MODE_PLAYBACK = 2;
    public static final int MODE_SUBTITLE_OVERLAY = 3;
    public static final int MODE_PLAYER_PROMPT = 4;

    private static final int MAX_TREE_DEPTH = 32;
    private static final int MAX_CHILDREN_PER_NODE = 64;
    private static final int FOCUS_SEARCH_BUDGET = 1600;

    private static final int RESCUE_FROM_BOTTOM_BAR = 1;
    private static final int RESCUE_FROM_TOP_BAR = 2;
    private static final int RESCUE_RETURN_FROM_DETAILS = 3;
    private static final int RESCUE_LOST_FOCUS = 4;

    private static final int ZONE_MIDDLE = 0;
    private static final int ZONE_TOP_BAR = 1;
    private static final int ZONE_BOTTOM_BAR = 2;

    private static volatile boolean serviceConnected = false;
    private static final Object LIVENESS_LOCK = new Object();
    private static LocalServerSocket livenessServerSocket = null;
    private static final List<LocalSocket> heldLivenessClients = new ArrayList<>();

    public static boolean isServiceAlive() {
        return serviceConnected;
    }

    private static void ensureLivenessSocketServerStarted() {
        synchronized (LIVENESS_LOCK) {
            if (livenessServerSocket != null) {
                return;
            }
            try {
                final LocalServerSocket server = new LocalServerSocket(NetflixKeepAliveService.getLivenessSocketName());
                livenessServerSocket = server;
                final int myUid = Process.myUid();
                Thread t = new Thread(() -> {
                    while (true) {
                        try {
                            LocalSocket client = server.accept();
                            if (client == null) {
                                continue;
                            }
                            if (client.getPeerCredentials().getUid() != myUid) {
                                client.close();
                                continue;
                            }
                            synchronized (LIVENESS_LOCK) {
                                heldLivenessClients.add(client);
                                while (heldLivenessClients.size() > 4) {
                                    LocalSocket old = heldLivenessClients.remove(0);
                                    try {
                                        old.close();
                                    } catch (Throwable ignored) {
                                    }
                                }
                            }
                        } catch (Throwable e) {
                            break;
                        }
                    }
                }, "z7x-vpn-liveness");
                t.setDaemon(true);
                t.start();
            } catch (Throwable ignored) {
            }
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService diagIoExecutor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "nf-remote-diag");
        t.setDaemon(true);
        return t;
    });

    private WindowManager windowManager;
    private AudioManager audioManager;
    private OverlayView overlayView;
    private WindowManager.LayoutParams overlayParams;
    private boolean overlayAdded = false;
    private boolean debugTelemetryEnabled = false;

    private volatile boolean netflixForeground = false;
    private boolean inPlayerActivity = false;
    private int currentMode = MODE_NATIVE_FOCUS;

    private int screenW = 1920;
    private int screenH = 1080;

    // Native Focus Frame bounds (snaps dynamically around focused Netflix poster/button)
    private final RectF nativeFocusRect = new RectF();
    private boolean hasNativeFocus = false;
    // True when nativeFocusRect represents a fallback target card while Compose is momentarily in Touch Mode
    private boolean usingFallbackHighlightTarget = false;

    // Remembers the last focused poster/CTA on the Lolomo poster grid before opening Show Details
    private final Rect lastMiddleContentRect = new Rect();
    private boolean hasLastMiddleContentRect = false;

    private int lastKnownFocusZone = ZONE_MIDDLE;
    private int lastKnownFocusCenterX = 960;
    private long lastZoneUpdatedAt = 0L;
    private long rescueCooldownUntil = 0L;
    private boolean wasOnNonLolomoScreen = false;
    private int lastDpadDirectionKey = 0;
    private long lastDpadPressAt = 0L;
    private boolean awaitingBackFromDetails = false;
    private long backPressedAt = 0L;

    // Diagnostic telemetry fields (flushed asynchronously off the UI thread)
    private String diagFocusId = "";
    private String diagFocusCls = "";
    private String diagLastEvent = "init";
    private String diagLastRescue = "none";
    private int diagNetflixWinCount = 0;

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
    private int suppressedBarRescueMode = 0;
    private int suppressedBarAnchorX = 960;

    private final Runnable refreshNativeFocusTask = () -> syncNativeFocusedNode(false);
    private final Runnable refreshAndWakeFocusTask = () -> syncNativeFocusedNode(true);
    private final Runnable postBackRescueTask = this::handlePostBackFocusSettlement;
    private final Runnable flushDiagTask = this::flushDiagnosticsAsync;

    private final Runnable nativeHoldSyncTicker = new Runnable() {
        @Override
        public void run() {
            if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS || !nativeDpadHeld) {
                return;
            }
            syncNativeFocusedNode(false);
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
        debugTelemetryEnabled = (getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0;
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        audioManager = (AudioManager) getSystemService(Context.AUDIO_SERVICE);
        updateScreenMetrics();
        syncRemoteKeyPrefs();
        cursorX = screenW * 0.5f;
        cursorY = screenH * 0.5f;
        ensureLivenessSocketServerStarted();
        NetflixKeepAliveService.ensureGuardEnabledIfPermitted(this);
        ensureVpnTunnelAliveInSameProcess();
        ensureOverlay();

        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        try {
            if (!roots.isEmpty()) {
                netflixForeground = true;
                AccessibilityNodeInfo topRoot = roots.get(0);
                if (hasNodeIdBounded(topRoot, "playerTappableContainerTestTag", 0, new int[]{120})
                        || hasNodeIdBounded(topRoot, "Interrupter", 0, new int[]{100})) {
                    inPlayerActivity = true;
                    currentMode = MODE_PLAYBACK;
                } else {
                    inPlayerActivity = false;
                    currentMode = MODE_NATIVE_FOCUS;
                    scheduleNativeFocusSync(true);
                }
                syncKeepScreenOn();
                if (overlayView != null) {
                    overlayView.setVisibility(View.VISIBLE);
                    overlayView.invalidate();
                }
            } else if (overlayView != null) {
                overlayView.setVisibility(View.GONE);
            }
        } finally {
            recycleAll(roots);
        }
        diagLastEvent = "connected";
        scheduleDiagFlush();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) {
            return;
        }
        int type = event.getEventType();
        CharSequence pkgCs = event.getPackageName();
        String eventPkg = pkgCs != null ? pkgCs.toString() : "";

        // Self-heal foreground state if Netflix emits TYPE_VIEW_FOCUSED while netflixForeground was false
        if (type == AccessibilityEvent.TYPE_VIEW_FOCUSED) {
            if (!netflixForeground && NETFLIX_PKG.equals(eventPkg)) {
                String activeAppPkg = resolveActiveApplicationPackage(eventPkg, "");
                if (NETFLIX_PKG.equals(activeAppPkg)) {
                    enterNetflixForegroundState();
                }
            }
            if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS) {
                return;
            }
            AccessibilityNodeInfo src = event.getSource();
            if (src != null) {
                try {
                    // Only accept event.getSource() directly if it has no deeper focused semantics child
                    AccessibilityNodeInfo deeper = findDeepestFocusedChild(src, 0, new int[]{400});
                    if (deeper != null) {
                        try {
                            applyFocusedNode(deeper);
                        } finally {
                            deeper.recycle();
                        }
                    } else {
                        Rect r = new Rect();
                        src.getBoundsInScreen(r);
                        CharSequence clsCs = src.getClassName();
                        String cls = clsCs != null ? clsCs.toString() : "";
                        if (!isHostContainer(src, r, cls)) {
                            applyFocusedNode(src);
                        }
                    }
                } finally {
                    src.recycle();
                }
            }
            scheduleNativeFocusSync(false);
            return;
        }

        if (type != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            return;
        }

        CharSequence clsCs = event.getClassName();
        String cls = clsCs != null ? clsCs.toString() : "";

        // Ignore our own non-Activity/non-Dialog overlay notifications
        if (getPackageName().equals(eventPkg) && !cls.contains("MainActivity") && !cls.contains("Dialog")) {
            return;
        }
        // Ignore transient system / IME / Toast / XGIMI OSD windows unless the actual top TYPE_APPLICATION changed
        if (isTransientNonAppEvent(eventPkg, cls)) {
            return;
        }

        String activeAppPkg = resolveActiveApplicationPackage(eventPkg, cls);
        if (activeAppPkg.isEmpty()) {
            return;
        }

        boolean nowNetflix = NETFLIX_PKG.equals(activeAppPkg);
        boolean enteringNetflix = nowNetflix && !netflixForeground;
        diagLastEvent = "win:" + activeAppPkg + "/" + shorten(cls, 28);

        if (nowNetflix != netflixForeground) {
            if (nowNetflix) {
                enterNetflixForegroundState();
            } else {
                leaveNetflixForegroundState();
                scheduleDiagFlush();
                return;
            }
        }

        if (netflixForeground) {
            if (!overlayAdded) {
                ensureOverlay();
            }
            if (NETFLIX_PKG.equals(eventPkg) && isPlayerActivityClass(cls)) {
                if (!inPlayerActivity || enteringNetflix || currentMode == MODE_NATIVE_FOCUS || currentMode == MODE_FREE_CURSOR) {
                    inPlayerActivity = true;
                    hasNativeFocus = false;
                    usingFallbackHighlightTarget = false;
                    awaitingBackFromDetails = false;
                    promptButtonRects.clear();
                    currentMode = MODE_PLAYBACK;
                    heldDpadKey = 0;
                    nativeDpadHeld = false;
                    handler.removeCallbacks(cursorMoveTicker);
                    handler.removeCallbacks(nativeHoldSyncTicker);
                    showHud("🎬 观影模式：OK暂停/播放 · 左右快进退 · 上/下切上集/下集 · 短按菜单换字幕");
                }
            } else if (NETFLIX_PKG.equals(eventPkg)) {
                // Whether a top-level Netflix Activity OR a Netflix Dialog/BottomSheet opened/closed:
                // verify if we left PlayerActivity, and always re-sync focus!
                boolean stillInPlayer = inPlayerActivity && isPlayerUiCurrentlyPresent();
                if (!stillInPlayer && (inPlayerActivity || enteringNetflix
                        || currentMode == MODE_PLAYBACK
                        || currentMode == MODE_SUBTITLE_OVERLAY
                        || currentMode == MODE_PLAYER_PROMPT)) {
                    inPlayerActivity = false;
                    currentMode = MODE_NATIVE_FOCUS;
                    hasNativeFocus = false;
                    usingFallbackHighlightTarget = false;
                    promptButtonRects.clear();
                    showHud("🟨 选片高亮框跟随已启用 (若遇死角按钮可短按【菜单键】切飞鼠 · 长按菜单搜片)");
                }
                if (currentMode == MODE_NATIVE_FOCUS) {
                    // Schedule multi-step settlement sync (handles Dialog/Details sheet opening or closing!)
                    scheduleTransitionFocusSettlement();
                }
            }

            if (overlayView != null) {
                overlayView.invalidate();
            }

            String pendingQuery = VpnConfigManager.consumePendingSearchQuery(this);
            if (!pendingQuery.isEmpty()) {
                handler.postDelayed(() -> injectSearchQueryBounded(pendingQuery), 550L);
            }
            scheduleDiagFlush();
        }
    }

    private void enterNetflixForegroundState() {
        netflixForeground = true;
        heldDpadKey = 0;
        nativeDpadHeld = false;
        suppressedBarRescueKey = 0;
        handler.removeCallbacks(menuLongPressTask);
        handler.removeCallbacks(cursorMoveTicker);
        handler.removeCallbacks(nativeHoldSyncTicker);
        updateScreenMetrics();
        syncRemoteKeyPrefs();
        ensureVpnTunnelAliveInSameProcess();
        if (!overlayAdded) {
            ensureOverlay();
        } else if (overlayView != null && overlayView.getVisibility() != View.VISIBLE) {
            overlayView.setVisibility(View.VISIBLE);
        }
        syncKeepScreenOn();
    }

    private void leaveNetflixForegroundState() {
        netflixForeground = false;
        inPlayerActivity = false;
        hasNativeFocus = false;
        usingFallbackHighlightTarget = false;
        awaitingBackFromDetails = false;
        wasOnNonLolomoScreen = false;
        heldDpadKey = 0;
        nativeDpadHeld = false;
        suppressedBarRescueKey = 0;
        promptButtonRects.clear();
        handler.removeCallbacks(menuLongPressTask);
        handler.removeCallbacks(cursorMoveTicker);
        handler.removeCallbacks(nativeHoldSyncTicker);
        handler.removeCallbacks(refreshNativeFocusTask);
        handler.removeCallbacks(refreshAndWakeFocusTask);
        handler.removeCallbacks(postBackRescueTask);
        syncKeepScreenOn();
        if (overlayView != null) {
            overlayView.invalidate();
            // Release 1920x1080 Surface graphic buffers when Netflix is not in foreground
            overlayView.setVisibility(View.GONE);
        }
    }

    /**
     * Because Z7xVpnService and NetflixRemoteService share `:vpn`, if AccessibilityManagerService
     * binds or respawns `:vpn` while OEM background-start restrictions blocked Always-On VPN,
     * co-start Z7xVpnService directly inside this already-running `:vpn` process.
     */
    private void ensureVpnTunnelAliveInSameProcess() {
        if (Z7xVpnService.isTunnelActive()) {
            return;
        }
        try {
            if (VpnConfigManager.hasMihomoConfig(this) && VpnService.prepare(this) == null) {
                Intent svc = new Intent(this, Z7xVpnService.class);
                svc.setAction(Z7xVpnService.ACTION_START);
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private boolean isTransientNonAppEvent(String pkg, String cls) {
        if (pkg == null || pkg.isEmpty()) {
            return true;
        }
        if ("com.android.systemui".equals(pkg)
                || pkg.contains("inputmethod")
                || pkg.contains("keyboard")
                || "com.xgimi.duertts".equals(pkg)
                || "com.xgimi.vcontrol".equals(pkg)
                || "com.xgimi.gmservice".equals(pkg)
                || "com.xgimi.osd".equals(pkg)) {
            return true;
        }
        if (cls != null && cls.contains("Toast")) {
            return true;
        }
        return false;
    }

    /**
     * Determines the real foreground TYPE_APPLICATION package using interactive window layers,
     * preventing transient Toasts (`android`) or projector OSDs from falsely clearing `netflixForeground`.
     */
    private String resolveActiveApplicationPackage(String fallbackEventPkg, String eventCls) {
        // If Companion's own MainActivity or Search Dialog explicitly entered foreground, yield immediately
        if (getPackageName().equals(fallbackEventPkg)
                && (eventCls.contains("MainActivity") || eventCls.contains("Dialog"))) {
            return getPackageName();
        }
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null && !windows.isEmpty()) {
                String bestFocusedPkg = "";
                int bestFocusedLayer = Integer.MIN_VALUE;
                String bestActivePkg = "";
                int bestActiveLayer = Integer.MIN_VALUE;

                for (AccessibilityWindowInfo w : windows) {
                    if (w == null || w.getType() != AccessibilityWindowInfo.TYPE_APPLICATION) {
                        continue;
                    }
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r == null) {
                        continue;
                    }
                    String p = "";
                    try {
                        CharSequence cs = r.getPackageName();
                        if (cs != null) {
                            p = cs.toString();
                        }
                    } finally {
                        r.recycle();
                    }
                    if (p.isEmpty() || isTransientNonAppEvent(p, "")) {
                        continue;
                    }
                    int layer = w.getLayer();
                    if (w.isFocused() && layer >= bestFocusedLayer) {
                        bestFocusedLayer = layer;
                        bestFocusedPkg = p;
                    }
                    if ((w.isActive() || bestActivePkg.isEmpty()) && layer >= bestActiveLayer) {
                        bestActiveLayer = layer;
                        bestActivePkg = p;
                    }
                }
                if (!bestFocusedPkg.isEmpty()) {
                    return bestFocusedPkg;
                }
                if (!bestActivePkg.isEmpty()) {
                    return bestActivePkg;
                }
            }
        } catch (Throwable ignored) {
        }

        AccessibilityNodeInfo activeRoot = getRootInActiveWindow();
        if (activeRoot != null) {
            try {
                CharSequence cs = activeRoot.getPackageName();
                if (cs != null && cs.length() > 0) {
                    String p = cs.toString();
                    if (!isTransientNonAppEvent(p, "")) {
                        return p;
                    }
                }
            } finally {
                activeRoot.recycle();
            }
        }

        if ("android".equals(fallbackEventPkg) && netflixForeground) {
            // System package "android" transient overlay/toast while inside Netflix
            return NETFLIX_PKG;
        }
        return isTransientNonAppEvent(fallbackEventPkg, eventCls) ? "" : fallbackEventPkg;
    }

    /**
     * Collects all interactive Netflix `TYPE_APPLICATION` window roots ordered top-down
     * (focused window first, then active, then highest z-layer first so modal Details/Dropdown
     * sheets are always inspected before underlying Home). Caller MUST recycle all returned nodes.
     */
    private List<AccessibilityNodeInfo> collectNetflixApplicationRoots() {
        List<AccessibilityNodeInfo> result = new ArrayList<>();
        try {
            List<AccessibilityWindowInfo> windows = getWindows();
            if (windows != null && !windows.isEmpty()) {
                List<AccessibilityWindowInfo> nfWins = new ArrayList<>();
                for (AccessibilityWindowInfo w : windows) {
                    if (w != null && w.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) {
                        nfWins.add(w);
                    }
                }
                Collections.sort(nfWins, (a, b) -> {
                    if (a.isFocused() != b.isFocused()) {
                        return a.isFocused() ? -1 : 1;
                    }
                    if (a.isActive() != b.isActive()) {
                        return a.isActive() ? -1 : 1;
                    }
                    return Integer.compare(b.getLayer(), a.getLayer());
                });
                for (AccessibilityWindowInfo w : nfWins) {
                    AccessibilityNodeInfo r = w.getRoot();
                    if (r != null) {
                        CharSequence pkg = r.getPackageName();
                        if (pkg != null && NETFLIX_PKG.equals(pkg.toString())) {
                            result.add(r);
                        } else {
                            r.recycle();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }

        if (result.isEmpty()) {
            AccessibilityNodeInfo fallback = getRootInActiveWindow();
            if (fallback != null) {
                CharSequence pkg = fallback.getPackageName();
                if (pkg != null && NETFLIX_PKG.equals(pkg.toString())) {
                    result.add(fallback);
                } else {
                    fallback.recycle();
                }
            }
        }
        diagNetflixWinCount = result.size();
        return result;
    }

    private static void recycleAll(List<AccessibilityNodeInfo> nodes) {
        if (nodes == null) {
            return;
        }
        for (AccessibilityNodeInfo n : nodes) {
            if (n != null) {
                try {
                    n.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
        nodes.clear();
    }

    private boolean isPlayerUiCurrentlyPresent() {
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        try {
            for (AccessibilityNodeInfo r : roots) {
                if (hasNodeIdBounded(r, "playerTappableContainerTestTag", 0, new int[]{120})
                        || hasNodeIdBounded(r, "Interrupter", 0, new int[]{100})) {
                    return true;
                }
            }
            return false;
        } finally {
            recycleAll(roots);
        }
    }

    private void scheduleNativeFocusSync(boolean wakeIfLost) {
        handler.removeCallbacks(refreshNativeFocusTask);
        handler.postDelayed(refreshNativeFocusTask, 55L);
        handler.postDelayed(refreshNativeFocusTask, 190L);
        if (wakeIfLost) {
            handler.removeCallbacks(refreshAndWakeFocusTask);
            handler.postDelayed(refreshAndWakeFocusTask, 360L);
        } else {
            handler.postDelayed(refreshNativeFocusTask, 360L);
        }
    }

    private void scheduleTransitionFocusSettlement() {
        handler.removeCallbacks(refreshNativeFocusTask);
        handler.removeCallbacks(refreshAndWakeFocusTask);
        handler.postDelayed(refreshNativeFocusTask, 80L);
        handler.postDelayed(refreshNativeFocusTask, 240L);
        handler.postDelayed(refreshAndWakeFocusTask, 480L);
        handler.postDelayed(refreshAndWakeFocusTask, 850L);
        handler.postDelayed(refreshAndWakeFocusTask, 1300L);
    }

    private static boolean isTopFilterBarId(String id) {
        return id != null && (id.contains("content_bar") || id.contains("categories_selector"));
    }

    private static final class WindowTreeSnapshot {
        boolean hasVisibleTabBar;
        boolean hasVisibleTopFilterBar;
        boolean hasLolomoGrid;
        boolean hasProfileGate;
        AccessibilityNodeInfo treeFocusedLeaf; // must be recycled if non-null
    }

    private WindowTreeSnapshot inspectWindowTree(AccessibilityNodeInfo root) {
        WindowTreeSnapshot snap = new WindowTreeSnapshot();
        if (root == null) {
            return snap;
        }
        int[] budget = new int[]{2000};
        walkWindowSnapshot(root, 0, budget, snap);
        return snap;
    }

    private void walkWindowSnapshot(AccessibilityNodeInfo node, int depth, int[] budget, WindowTreeSnapshot snap) {
        if (node == null || depth > MAX_TREE_DEPTH || budget[0] <= 0) {
            return;
        }
        budget[0]--;
        String id = node.getViewIdResourceName();
        boolean visible = node.isVisibleToUser();

        if (id != null && !id.isEmpty()) {
            if (!snap.hasVisibleTabBar && visible && id.contains("tab_bar_item")) {
                snap.hasVisibleTabBar = true;
            }
            if (!snap.hasVisibleTopFilterBar && visible && isTopFilterBarId(id)) {
                Rect br = new Rect();
                node.getBoundsInScreen(br);
                if (br.height() >= 16 && br.bottom > 0) {
                    snap.hasVisibleTopFilterBar = true;
                }
            }
            if (!snap.hasLolomoGrid && (id.contains("lolomo_scrollable_column")
                    || id.contains("LolomoSuccess")
                    || id.contains("PinotCarouselSection")
                    || id.contains("PinotUIEntity"))) {
                snap.hasLolomoGrid = true;
            }
            if (!snap.hasProfileGate && id.contains("promo_profile_gate")) {
                snap.hasProfileGate = true;
            }
        }

        int count = Math.min(node.getChildCount(), MAX_CHILDREN_PER_NODE);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            walkWindowSnapshot(child, depth + 1, budget, snap);
            child.recycle();
        }

        // Post-order check ensures deepest focused leaf wins over ancestor containers
        if (snap.treeFocusedLeaf == null && visible && node.isFocused()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            CharSequence clsCs = node.getClassName();
            String cls = clsCs != null ? clsCs.toString() : "";
            if (!isHostContainer(node, r, cls) && r.width() >= 16 && r.height() >= 16) {
                snap.treeFocusedLeaf = AccessibilityNodeInfo.obtain(node);
            }
        }
    }

    private AccessibilityNodeInfo resolveFocusedNodeWithSnapshot(AccessibilityNodeInfo root, WindowTreeSnapshot snap) {
        if (root == null) {
            return null;
        }
        AccessibilityNodeInfo direct = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (direct != null) {
            AccessibilityNodeInfo deeper = findDeepestFocusedChild(direct, 0, new int[]{FOCUS_SEARCH_BUDGET});
            if (deeper != null) {
                direct.recycle();
                if (snap != null && snap.treeFocusedLeaf != null) {
                    snap.treeFocusedLeaf.recycle();
                    snap.treeFocusedLeaf = null;
                }
                return deeper;
            }
            Rect r = new Rect();
            direct.getBoundsInScreen(r);
            CharSequence clsCs = direct.getClassName();
            String cls = clsCs != null ? clsCs.toString() : "";
            if (!isHostContainer(direct, r, cls) && r.width() >= 16 && r.height() >= 16) {
                if (snap != null && snap.treeFocusedLeaf != null) {
                    snap.treeFocusedLeaf.recycle();
                    snap.treeFocusedLeaf = null;
                }
                return direct;
            }
            direct.recycle();
        }
        if (snap != null && snap.treeFocusedLeaf != null) {
            AccessibilityNodeInfo leaf = snap.treeFocusedLeaf;
            snap.treeFocusedLeaf = null;
            return leaf;
        }
        return findDeepestFocusedChild(root, 0, new int[]{FOCUS_SEARCH_BUDGET});
    }

    private void syncNativeFocusedNode(boolean autoWakeIfNoFocus) {
        if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS) {
            return;
        }
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return;
        }
        WindowTreeSnapshot primarySnap = null;
        try {
            long nowUptime = SystemClock.uptimeMillis();
            AccessibilityNodeInfo primaryRoot = roots.get(0);
            primarySnap = inspectWindowTree(primaryRoot);
            boolean primaryHasTabBar = primarySnap.hasVisibleTabBar;
            boolean primaryHasLolomoGrid = primarySnap.hasLolomoGrid;

            // In Netflix 9.x tablet/landscape UI, Show Details keeps the floating bottom tab bar visible,
            // while replacing `lolomo_scrollable_column` with the Details view!
            // Tracking `primaryHasLolomoGrid` cleanly detects returning from Show Details -> Poster Grid
            // across Home, '节目' (TV Shows), and '电影' (Movies) for ALL remote types.
            boolean justReturnedToLolomoGrid = false;
            if (!primaryHasLolomoGrid && primaryHasTabBar) {
                wasOnNonLolomoScreen = true;
            } else if (!primaryHasLolomoGrid && !primarySnap.hasProfileGate) {
                wasOnNonLolomoScreen = true;
            } else if (primaryHasLolomoGrid && wasOnNonLolomoScreen) {
                wasOnNonLolomoScreen = false;
                justReturnedToLolomoGrid = true;
            }

            AccessibilityNodeInfo primaryFocused = resolveFocusedNodeWithSnapshot(primaryRoot, primarySnap);

            if ((justReturnedToLolomoGrid || (awaitingBackFromDetails && nowUptime - backPressedAt <= 2200L))
                    && primaryHasLolomoGrid
                    && nowUptime >= rescueCooldownUntil) {
                if (primaryFocused == null) {
                    awaitingBackFromDetails = false;
                    rescueFocusToMiddleContent(primaryRoot, primaryHasTabBar, RESCUE_RETURN_FROM_DETAILS,
                            hasLastMiddleContentRect ? lastMiddleContentRect.centerX() : (int) cursorX);
                    return;
                }
                Rect fr = new Rect();
                primaryFocused.getBoundsInScreen(fr);
                String fid = primaryFocused.getViewIdResourceName();
                if (isBottomNavBarNode(fid, fr, primaryHasTabBar)) {
                    primaryFocused.recycle();
                    awaitingBackFromDetails = false;
                    rescueFocusToMiddleContent(primaryRoot, primaryHasTabBar, RESCUE_RETURN_FROM_DETAILS,
                            hasLastMiddleContentRect ? lastMiddleContentRect.centerX() : fr.centerX());
                    return;
                }
            }

            AccessibilityNodeInfo focused = primaryFocused;
            AccessibilityNodeInfo ownerRoot = (focused != null) ? primaryRoot : null;
            WindowTreeSnapshot ownerSnap = (focused != null) ? primarySnap : null;

            if (focused == null) {
                for (int i = 1; i < roots.size(); i++) {
                    AccessibilityNodeInfo r = roots.get(i);
                    WindowTreeSnapshot s = inspectWindowTree(r);
                    AccessibilityNodeInfo f = resolveFocusedNodeWithSnapshot(r, s);
                    if (s.treeFocusedLeaf != null) {
                        s.treeFocusedLeaf.recycle();
                        s.treeFocusedLeaf = null;
                    }
                    if (f != null) {
                        focused = f;
                        ownerRoot = r;
                        ownerSnap = s;
                        break;
                    }
                }
            }

            if (focused != null) {
                try {
                    Rect r = new Rect();
                    focused.getBoundsInScreen(r);
                    String id = focused.getViewIdResourceName();
                    boolean hasTabBar = ownerSnap != null && ownerSnap.hasVisibleTabBar;
                    boolean hasTopFilterBar = ownerSnap != null && ownerSnap.hasVisibleTopFilterBar;
                    boolean onLolomo = ownerSnap != null && ownerSnap.hasLolomoGrid;
                    int newZone = classifyFocusZone(id, r, hasTopFilterBar, hasTabBar);

                    // Universal Bar-Teleportation Guard:
                    // Catches direct Top<->Bottom zone jumps across Middle Content for ALL remote types.
                    if (ownerRoot != null && nowUptime >= rescueCooldownUntil && (nowUptime - lastZoneUpdatedAt <= 15_000L)) {
                        if (lastKnownFocusZone == ZONE_TOP_BAR && newZone == ZONE_BOTTOM_BAR) {
                            rescueFocusToMiddleContent(ownerRoot, hasTabBar, RESCUE_FROM_TOP_BAR, lastKnownFocusCenterX);
                            return;
                        }
                        if (lastKnownFocusZone == ZONE_BOTTOM_BAR && newZone == ZONE_TOP_BAR) {
                            rescueFocusToMiddleContent(ownerRoot, hasTabBar, RESCUE_FROM_BOTTOM_BAR, lastKnownFocusCenterX);
                            return;
                        }
                    }

                    lastKnownFocusZone = newZone;
                    lastKnownFocusCenterX = r.centerX();
                    lastZoneUpdatedAt = nowUptime;
                    applyFocusedNode(focused, onLolomo);
                } finally {
                    focused.recycle();
                }
                return;
            }

            // No node in ANY Netflix window currently has keyboard focus!
            if ((autoWakeIfNoFocus || justReturnedToLolomoGrid) && !usingFallbackHighlightTarget && nowUptime >= rescueCooldownUntil) {
                int mode = (hasLastMiddleContentRect && primaryHasLolomoGrid)
                        ? RESCUE_RETURN_FROM_DETAILS
                        : RESCUE_LOST_FOCUS;
                rescueFocusToMiddleContent(primaryRoot, primaryHasTabBar, mode,
                        hasLastMiddleContentRect ? lastMiddleContentRect.centerX() : (int) cursorX);
            }
        } finally {
            if (primarySnap != null && primarySnap.treeFocusedLeaf != null) {
                primarySnap.treeFocusedLeaf.recycle();
                primarySnap.treeFocusedLeaf = null;
            }
            recycleAll(roots);
            scheduleDiagFlush();
        }
    }

    /**
     * Deep, R8-obfuscation-proof search for the actual focused leaf widget/semantics node.
     * Always checks for deeper focused semantics children inside `FOCUS_INPUT` BEFORE accepting
     * `direct`, so obfuscated `o.aUI` ComposeViews of any dimensions never swallow leaf focus.
     */
    private AccessibilityNodeInfo findActualFocusedNodeInRoot(AccessibilityNodeInfo root) {
        if (root == null) {
            return null;
        }
        AccessibilityNodeInfo direct = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (direct != null) {
            int[] subBudget = new int[]{FOCUS_SEARCH_BUDGET};
            AccessibilityNodeInfo deeper = findDeepestFocusedChild(direct, 0, subBudget);
            if (deeper != null) {
                direct.recycle();
                return deeper;
            }
            Rect r = new Rect();
            direct.getBoundsInScreen(r);
            CharSequence clsCs = direct.getClassName();
            String cls = clsCs != null ? clsCs.toString() : "";
            if (!isHostContainer(direct, r, cls) && r.width() >= 16 && r.height() >= 16) {
                return direct;
            }
            direct.recycle();
        }
        int[] rootBudget = new int[]{FOCUS_SEARCH_BUDGET};
        return findDeepestFocusedChild(root, 0, rootBudget);
    }

    private AccessibilityNodeInfo findDeepestFocusedChild(AccessibilityNodeInfo node, int depth, int[] budget) {
        if (node == null || depth > MAX_TREE_DEPTH || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        int count = Math.min(node.getChildCount(), MAX_CHILDREN_PER_NODE);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child == null) {
                continue;
            }
            AccessibilityNodeInfo deeper = findDeepestFocusedChild(child, depth + 1, budget);
            if (deeper != null) {
                child.recycle();
                return deeper;
            }
            if (child.isFocused() && child.isVisibleToUser()) {
                Rect r = new Rect();
                child.getBoundsInScreen(r);
                CharSequence clsCs = child.getClassName();
                String cls = clsCs != null ? clsCs.toString() : "";
                if (!isHostContainer(child, r, cls) && r.width() >= 16 && r.height() >= 16) {
                    return child;
                }
            }
            child.recycle();
        }
        return null;
    }

    private boolean isHostContainer(AccessibilityNodeInfo node, Rect r, String cls) {
        if (cls != null && cls.contains("ComposeView")) {
            return true;
        }
        // Fullscreen container ([0,0][1920,1080])
        if (r.width() >= screenW - 12 && r.height() >= screenH - 36) {
            return true;
        }
        // Full-width unclickable bar/sheet host ComposeView (e.g. o.aUI [0,78][1920,186] or [0,954][1920,1080])
        if (!node.isClickable() && r.width() >= screenW - 8) {
            if (r.top <= 90 || r.bottom >= screenH - 140 || r.height() >= screenH - 180) {
                return true;
            }
        }
        return false;
    }

    private void applyFocusedNode(AccessibilityNodeInfo node) {
        applyFocusedNode(node, false);
    }

    private void applyFocusedNode(AccessibilityNodeInfo node, boolean saveAsLolomoPoster) {
        if (node == null) {
            return;
        }
        Rect r = new Rect();
        node.getBoundsInScreen(r);
        String id = node.getViewIdResourceName();
        CharSequence clsCs = node.getClassName();
        String cls = clsCs != null ? clsCs.toString() : "";

        if (!applyNativeFocusRectIfValid(r)) {
            return;
        }
        usingFallbackHighlightTarget = false;
        diagFocusId = id != null ? id : "";
        diagFocusCls = cls;

        // Only remember middle-band poster coordinates while on the Lolomo grid so moving inside
        // Show Details never overwrites the poster we want to return to on BACK!
        boolean isBarId = isTopFilterBarId(id) || (id != null && id.contains("tab_bar_item"));
        boolean isPinotPoster = id != null && (id.contains("PinotUIEntity") || id.contains("billboard"));
        if ((saveAsLolomoPoster || isPinotPoster)
                && !isBarId
                && r.bottom > screenH * 0.175f
                && !(r.top >= screenH * 0.875f && r.height() <= screenH * 0.14f)) {
            lastMiddleContentRect.set(r);
            hasLastMiddleContentRect = true;
        }
    }

    private boolean applyNativeFocusRectIfValid(Rect r) {
        if (r == null) {
            return false;
        }
        int w = r.width();
        int h = r.height();
        if (w < 16 || h < 16 || (w >= screenW - 12 && h >= screenH - 36)) {
            return false;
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
        return true;
    }

    private static boolean isPlayerActivityClass(String cls) {
        return cls != null && (cls.contains("PlayerActivity") || cls.contains(".ui.player."));
    }

    @Override
    protected boolean onKeyEvent(KeyEvent event) {
        if (!netflixForeground || event == null) {
            return false;
        }
        int keyCode = event.getKeyCode();
        int action = event.getAction();

        // Always pass through Volume Up, Volume Down, Mute, Home, and projector hardware keys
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
                    awaitingBackFromDetails = true;
                    backPressedAt = SystemClock.uptimeMillis();
                    scheduleTransitionFocusSettlement();
                    handler.removeCallbacks(postBackRescueTask);
                    handler.postDelayed(postBackRescueTask, 280L);
                    handler.postDelayed(postBackRescueTask, 550L);
                    handler.postDelayed(postBackRescueTask, 950L);
                }
            }
            return false;
        }

        // Hot-reload custom remote keybindings across processes via O(1) stat(2) check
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
        // MODE_NATIVE_FOCUS (Browsing) with Deterministic Bar Escape & Focus Recovery
        // ------------------------------------------------------------------
        if (currentMode == MODE_NATIVE_FOCUS) {
            if (isDpadDirection(keyCode)) {
                if (action == KeyEvent.ACTION_DOWN) {
                    lastDpadDirectionKey = keyCode;
                    lastDpadPressAt = SystemClock.uptimeMillis();
                    awaitingBackFromDetails = false;

                    if (event.getRepeatCount() == 0) {
                        int[] anchorOut = new int[]{(int) cursorX};
                        int barRescueMode = detectBarEscapeNeeded(keyCode, anchorOut);
                        if (barRescueMode != 0) {
                            suppressedBarRescueKey = keyCode;
                            suppressedBarRescueMode = barRescueMode;
                            suppressedBarAnchorX = anchorOut[0];
                            return true;
                        }
                    }
                    nativeDpadHeld = true;
                    scheduleNativeFocusSync(false);
                    handler.removeCallbacks(nativeHoldSyncTicker);
                    handler.postDelayed(nativeHoldSyncTicker, 160L);
                } else if (action == KeyEvent.ACTION_UP) {
                    if (suppressedBarRescueKey == keyCode) {
                        final int mode = suppressedBarRescueMode;
                        final int anchorX = suppressedBarAnchorX;
                        suppressedBarRescueKey = 0;
                        suppressedBarRescueMode = 0;
                        executeBarEscapeNow(mode, anchorX);
                        return true;
                    }
                    nativeDpadHeld = false;
                    handler.removeCallbacks(nativeHoldSyncTicker);
                    // Pass wakeIfLost=true so if focus was lost after closing a sheet, 1 D-pad press wakes it!
                    scheduleNativeFocusSync(true);
                }
                return false;
            } else if (isConfirmKey(keyCode)) {
                // If Compose is momentarily in Touch Mode on a fallback-highlighted card, click it directly!
                if (usingFallbackHighlightTarget && hasNativeFocus) {
                    if (action == KeyEvent.ACTION_UP && !event.isCanceled()) {
                        usingFallbackHighlightTarget = false;
                        dispatchTap(nativeFocusRect.centerX(), nativeFocusRect.centerY());
                        scheduleTransitionFocusSettlement();
                    }
                    return true;
                }
                if (action == KeyEvent.ACTION_UP) {
                    awaitingBackFromDetails = false;
                    scheduleTransitionFocusSettlement();
                }
                return false;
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
                    List<Rect> promptBtns = findActivePlayerPromptButtons();
                    if (!promptBtns.isEmpty()) {
                        promptButtonRects.clear();
                        promptButtonRects.addAll(promptBtns);
                        promptFocusIdx = 0;
                        if (isConfirmKey(keyCode)) {
                            Rect first = promptButtonRects.get(0);
                            promptButtonRects.clear();
                            dispatchTap(first.exactCenterX(), first.exactCenterY());
                            showHud("▶ 已确认继续观看");
                        } else {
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
        diagIoExecutor.shutdownNow();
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
    // Deterministic Top/Bottom Bar Escape & Details->Back Poster Focus Engine
    // =========================================================================

    private static final class FocusCandidate {
        final AccessibilityNodeInfo node; // owned by candidate list; must be recycled
        final Rect rect;
        final String id;
        final boolean hasFocusableChild;

        FocusCandidate(AccessibilityNodeInfo node, Rect rect, String id, boolean hasFocusableChild) {
            this.node = node;
            this.rect = rect;
            this.id = id != null ? id : "";
            this.hasFocusableChild = hasFocusableChild;
        }
    }

    private boolean isBottomNavBarNode(String id, Rect r, boolean hasTabBarInTree) {
        if (id != null && id.contains("tab_bar_item")) {
            return true;
        }
        return hasTabBarInTree && r.top >= screenH * 0.875f && r.height() <= screenH * 0.14f;
    }

    private boolean isTopGenreOrHeaderNode(String id, Rect r, boolean hasTopFilterBarInTree, boolean hasTabBarInTree) {
        if (isTopFilterBarId(id)) {
            return true;
        }
        // Top Genre / Categories chip row region (y ~ 68..190) when top filter bar exists
        if (hasTopFilterBarInTree && r.top >= screenH * 0.06f && r.bottom <= screenH * 0.19f && r.height() < 150) {
            return true;
        }
        // Top-most action header (y <= 97) when NO visible genre/category chip bar exists underneath it
        if (!hasTopFilterBarInTree && hasTabBarInTree && r.bottom <= screenH * 0.09f) {
            return true;
        }
        return false;
    }

    private int classifyFocusZone(String id, Rect r, boolean hasTopFilterBar, boolean hasTabBar) {
        if (isBottomNavBarNode(id, r, hasTabBar)) {
            return ZONE_BOTTOM_BAR;
        }
        if (isTopFilterBarId(id) || (r.bottom <= screenH * 0.19f && (hasTopFilterBar || hasTabBar))) {
            return ZONE_TOP_BAR;
        }
        return ZONE_MIDDLE;
    }

    /**
     * Checks on ACTION_DOWN whether pressing UP or DOWN would trigger Netflix's sibling-ComposeView
     * FocusFinder trap (jumping over middle posters straight to the opposite bar).
     */
    private int detectBarEscapeNeeded(int keyCode, int[] anchorXOut) {
        if (keyCode != KeyEvent.KEYCODE_DPAD_UP && keyCode != KeyEvent.KEYCODE_DPAD_DOWN) {
            return 0;
        }
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return 0;
        }
        WindowTreeSnapshot snap = null;
        try {
            // Only intervene on main multi-bar screens (if a modal Dropdown/Dialog window is on top without bars, let native D-pad work)
            AccessibilityNodeInfo topRoot = roots.get(0);
            snap = inspectWindowTree(topRoot);
            AccessibilityNodeInfo focused = resolveFocusedNodeWithSnapshot(topRoot, snap);
            if (focused == null) {
                return 0;
            }
            String id;
            Rect curRect = new Rect();
            try {
                id = focused.getViewIdResourceName();
                focused.getBoundsInScreen(curRect);
            } finally {
                focused.recycle();
            }
            anchorXOut[0] = curRect.centerX();

            boolean hasTabBar = snap.hasVisibleTabBar;
            boolean hasTopFilterBar = snap.hasVisibleTopFilterBar;

            boolean wantUpFromBottom = (keyCode == KeyEvent.KEYCODE_DPAD_UP)
                    && isBottomNavBarNode(id, curRect, hasTabBar);
            boolean wantDownFromTop = (keyCode == KeyEvent.KEYCODE_DPAD_DOWN)
                    && isTopGenreOrHeaderNode(id, curRect, hasTopFilterBar, hasTabBar);

            if (!wantUpFromBottom && !wantDownFromTop) {
                return 0;
            }

            // Confirm at least one focusable middle-content item exists on this screen
            List<FocusCandidate> middle = new ArrayList<>();
            try {
                collectMiddleContentCandidates(topRoot, 0, new int[]{FOCUS_SEARCH_BUDGET}, hasTabBar, middle);
                if (middle.isEmpty()) {
                    return 0;
                }
                return wantUpFromBottom ? RESCUE_FROM_BOTTOM_BAR : RESCUE_FROM_TOP_BAR;
            } finally {
                recycleCandidates(middle);
            }
        } finally {
            if (snap != null && snap.treeFocusedLeaf != null) {
                snap.treeFocusedLeaf.recycle();
                snap.treeFocusedLeaf = null;
            }
            recycleAll(roots);
        }
    }

    private void handlePostBackFocusSettlement() {
        if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS || inPlayerActivity) {
            return;
        }
        if (!awaitingBackFromDetails || SystemClock.uptimeMillis() - backPressedAt > 2500L) {
            awaitingBackFromDetails = false;
            return;
        }
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return;
        }
        WindowTreeSnapshot snap = null;
        try {
            AccessibilityNodeInfo topRoot = roots.get(0);
            snap = inspectWindowTree(topRoot);
            boolean hasTabBar = snap.hasVisibleTabBar;
            AccessibilityNodeInfo focused = resolveFocusedNodeWithSnapshot(topRoot, snap);
            if (focused == null) {
                awaitingBackFromDetails = false;
                int mode = (hasTabBar && snap.hasLolomoGrid) ? RESCUE_RETURN_FROM_DETAILS : RESCUE_LOST_FOCUS;
                rescueFocusToMiddleContent(topRoot, hasTabBar, mode,
                        hasLastMiddleContentRect ? lastMiddleContentRect.centerX() : (int) cursorX);
                return;
            }
            Rect fr = new Rect();
            String fid = focused.getViewIdResourceName();
            focused.getBoundsInScreen(fr);
            focused.recycle();

            if (hasTabBar && isBottomNavBarNode(fid, fr, true)) {
                awaitingBackFromDetails = false;
                rescueFocusToMiddleContent(topRoot, true, RESCUE_RETURN_FROM_DETAILS,
                        hasLastMiddleContentRect ? lastMiddleContentRect.centerX() : fr.centerX());
            } else if (hasTabBar && !isTopGenreOrHeaderNode(fid, fr, snap.hasVisibleTopFilterBar, true)) {
                // Already landed cleanly on a middle-band poster!
                awaitingBackFromDetails = false;
                syncNativeFocusedNode(false);
            }
        } finally {
            if (snap != null && snap.treeFocusedLeaf != null) {
                snap.treeFocusedLeaf.recycle();
                snap.treeFocusedLeaf = null;
            }
            recycleAll(roots);
        }
    }

    private void executeBarEscapeNow(final int rescueMode, final int anchorX) {
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return;
        }
        WindowTreeSnapshot snap = null;
        try {
            AccessibilityNodeInfo topRoot = roots.get(0);
            snap = inspectWindowTree(topRoot);
            rescueFocusToMiddleContent(topRoot, snap.hasVisibleTabBar, rescueMode, anchorX);
        } finally {
            if (snap != null && snap.treeFocusedLeaf != null) {
                snap.treeFocusedLeaf.recycle();
                snap.treeFocusedLeaf = null;
            }
            recycleAll(roots);
        }
    }

    /**
     * Moves keyboard focus and the Neon-Gold highlight frame directly onto the best visible
     * middle-band poster/CTA. Verifies 80ms later that Android surrendered bar View focus; if
     * Android 9's sibling ComposeView held onto `.F......` focus, performs a micro-swipe to break
     * the bar's View focus and immediately re-applies `ACTION_FOCUS` on the target card.
     */
    private void rescueFocusToMiddleContent(AccessibilityNodeInfo root, final boolean hasTabBar,
                                            final int rescueMode, final int anchorX) {
        List<FocusCandidate> candidates = new ArrayList<>();
        try {
            collectMiddleContentCandidates(root, 0, new int[]{FOCUS_SEARCH_BUDGET}, hasTabBar, candidates);
            if (candidates.isEmpty()) {
                return;
            }
            sortCandidatesForRescue(candidates, rescueMode, anchorX);

            FocusCandidate chosen = candidates.get(0);
            boolean focusedOk = false;
            for (FocusCandidate c : candidates) {
                if (requestFocusWithHostChain(c.node)) {
                    chosen = c;
                    focusedOk = true;
                    break;
                }
            }

            // Snap Neon-Gold frame immediately onto the chosen card (zero blank frame!)
            rescueCooldownUntil = SystemClock.uptimeMillis() + 420L;
            final Rect chosenRect = new Rect(chosen.rect);
            applyNativeFocusRectIfValid(chosenRect);
            usingFallbackHighlightTarget = !focusedOk;
            lastKnownFocusZone = ZONE_MIDDLE;
            lastKnownFocusCenterX = chosenRect.centerX();
            lastZoneUpdatedAt = SystemClock.uptimeMillis();
            diagLastRescue = "mode=" + rescueMode + ":direct=" + focusedOk + ":id=" + shorten(chosen.id, 24) + ":rect=" + chosenRect.toShortString();
            scheduleDiagFlush();

            // Verify 80ms later whether actual focus moved off the Top/Bottom Bar into Middle Content
            handler.postDelayed(() -> verifyMiddleLandingOrSwipeFallback(rescueMode, anchorX, chosenRect), 80L);
        } finally {
            recycleCandidates(candidates);
        }
    }

    private void verifyMiddleLandingOrSwipeFallback(final int rescueMode, final int anchorX, final Rect expectedRect) {
        if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS || inPlayerActivity) {
            return;
        }
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return;
        }
        WindowTreeSnapshot snap = null;
        try {
            AccessibilityNodeInfo topRoot = roots.get(0);
            snap = inspectWindowTree(topRoot);
            boolean hasTabBar = snap.hasVisibleTabBar;
            boolean hasTopFilterBar = snap.hasVisibleTopFilterBar;
            AccessibilityNodeInfo focused = resolveFocusedNodeWithSnapshot(topRoot, snap);
            if (focused != null) {
                Rect fr = new Rect();
                String fid = focused.getViewIdResourceName();
                focused.getBoundsInScreen(fr);
                boolean stillOnBar = isBottomNavBarNode(fid, fr, hasTabBar)
                        || isTopGenreOrHeaderNode(fid, fr, hasTopFilterBar, hasTabBar);
                if (!stillOnBar) {
                    // Direct ACTION_FOCUS succeeded cleanly!
                    applyFocusedNode(focused, snap.hasLolomoGrid);
                    focused.recycle();
                    return;
                }
                focused.recycle();
            } else if (!hasTabBar) {
                // On a Details/modal page without bars: keep expectedRect highlighted & clickable
                applyNativeFocusRectIfValid(expectedRect);
                usingFallbackHighlightTarget = true;
                return;
            }

            // Fallback: Android 9 sibling ComposeView held `.F......` focus on the bar.
            // Break bar focus with a tiny middle-viewport touch drag, then re-focus the poster!
            boolean upward = (rescueMode != RESCUE_FROM_TOP_BAR);
            applyNativeFocusRectIfValid(expectedRect);
            usingFallbackHighlightTarget = true;
            diagLastRescue = "mode=" + rescueMode + ":swipe_fallback";
            scheduleDiagFlush();

            dispatchPosterFocusRescueSwipe(upward);
            handler.postDelayed(() -> {
                if (!netflixForeground || currentMode != MODE_NATIVE_FOCUS || inPlayerActivity) {
                    return;
                }
                List<AccessibilityNodeInfo> postRoots = collectNetflixApplicationRoots();
                try {
                    if (!postRoots.isEmpty()) {
                        AccessibilityNodeInfo r0 = postRoots.get(0);
                        List<FocusCandidate> postCands = new ArrayList<>();
                        try {
                            boolean postHasTab = hasNodeIdBounded(r0, "tab_bar_item", 0, new int[]{350});
                            collectMiddleContentCandidates(r0, 0, new int[]{FOCUS_SEARCH_BUDGET}, postHasTab, postCands);
                            if (!postCands.isEmpty()) {
                                sortCandidatesForRescue(postCands, rescueMode, anchorX);
                                FocusCandidate best = postCands.get(0);
                                boolean ok = false;
                                for (FocusCandidate c : postCands) {
                                    if (requestFocusWithHostChain(c.node)) {
                                        best = c;
                                        ok = true;
                                        break;
                                    }
                                }
                                applyNativeFocusRectIfValid(best.rect);
                                usingFallbackHighlightTarget = !ok;
                                if (ok) {
                                    scheduleNativeFocusSync(false);
                                }
                            }
                        } finally {
                            recycleCandidates(postCands);
                        }
                    }
                } finally {
                    recycleAll(postRoots);
                }
                scheduleDiagFlush();
            }, 195L);
        } finally {
            if (snap != null && snap.treeFocusedLeaf != null) {
                snap.treeFocusedLeaf.recycle();
                snap.treeFocusedLeaf = null;
            }
            recycleAll(roots);
        }
    }

    private static boolean requestFocusWithHostChain(AccessibilityNodeInfo target) {
        if (target == null) {
            return false;
        }
        // Try focusing target directly first
        if (target.performAction(AccessibilityNodeInfo.ACTION_FOCUS)) {
            return true;
        }
        // Walk up to nearest focusable ancestor (e.g. host ComposeView o.aUI) to pull Android View focus first
        List<AccessibilityNodeInfo> parents = new ArrayList<>();
        AccessibilityNodeInfo cur = target.getParent();
        int hops = 0;
        while (cur != null && hops < 10) {
            parents.add(cur);
            cur = cur.getParent();
            hops++;
        }
        try {
            for (int i = parents.size() - 1; i >= 0; i--) {
                AccessibilityNodeInfo p = parents.get(i);
                if (p.isFocusable()) {
                    p.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
                }
            }
        } finally {
            recycleAll(parents);
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
    }

    private boolean collectMiddleContentCandidates(AccessibilityNodeInfo node, int depth, int[] budget,
                                                   boolean hasTabBar, List<FocusCandidate> out) {
        if (node == null || depth > MAX_TREE_DEPTH || budget[0] <= 0) {
            return false;
        }
        budget[0]--;
        String id = node.getViewIdResourceName();
        // Prune entire Top Content / Category Chip Bar and Bottom Tab Bar subtrees immediately
        if (isTopFilterBarId(id) || (id != null && id.contains("tab_bar_item"))) {
            return false;
        }

        boolean anyChildFocusable = false;
        int count = Math.min(node.getChildCount(), MAX_CHILDREN_PER_NODE);
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) {
                if (collectMiddleContentCandidates(child, depth + 1, budget, hasTabBar, out)) {
                    anyChildFocusable = true;
                }
                child.recycle();
            }
        }

        if (node.isFocusable() && node.isVisibleToUser()) {
            Rect r = new Rect();
            node.getBoundsInScreen(r);
            CharSequence clsCs = node.getClassName();
            String cls = clsCs != null ? clsCs.toString() : "";

            boolean validMiddle = !isHostContainer(node, r, cls)
                    && !isBottomNavBarNode(id, r, hasTabBar)
                    && r.width() >= 44
                    && r.height() >= 34
                    && r.right > 20
                    && r.left < screenW - 20
                    && r.bottom > (hasTabBar ? screenH * 0.175f : 76f)
                    && r.top < (hasTabBar ? screenH - 80 : screenH - 36);

            if (validMiddle) {
                out.add(new FocusCandidate(AccessibilityNodeInfo.obtain(node), r, id, anyChildFocusable));
                return true;
            }
        }
        return anyChildFocusable;
    }

    private void sortCandidatesForRescue(List<FocusCandidate> list, final int rescueMode, final int anchorX) {
        final int targetX = (anchorX > 0 && anchorX < screenW) ? anchorX : (screenW / 2);
        Collections.sort(list, (a, b) -> {
            // Prefer leaf cards/buttons (e.g. PinotUIEntity, PlayButton) over giant wrapper containers that hold inner buttons
            if (a.hasFocusableChild != b.hasFocusableChild) {
                return a.hasFocusableChild ? 1 : -1;
            }
            if (rescueMode == RESCUE_RETURN_FROM_DETAILS && hasLastMiddleContentRect) {
                int da = Math.abs(a.rect.centerX() - lastMiddleContentRect.centerX())
                        + Math.abs(a.rect.centerY() - lastMiddleContentRect.centerY()) * 2;
                int db = Math.abs(b.rect.centerX() - lastMiddleContentRect.centerX())
                        + Math.abs(b.rect.centerY() - lastMiddleContentRect.centerY()) * 2;
                return Integer.compare(da, db);
            }
            if (rescueMode == RESCUE_FROM_TOP_BAR || rescueMode == RESCUE_LOST_FOCUS) {
                // Top-most visible row first; within same row (|top diff| <= 65px), closest horizontally to anchorX
                if (Math.abs(a.rect.top - b.rect.top) > 65) {
                    return Integer.compare(a.rect.top, b.rect.top);
                }
                return Integer.compare(Math.abs(a.rect.centerX() - targetX), Math.abs(b.rect.centerX() - targetX));
            }
            // RESCUE_FROM_BOTTOM_BAR: bottom-most visible poster/button above bottom bar first
            if (Math.abs(a.rect.bottom - b.rect.bottom) > 65) {
                return Integer.compare(b.rect.bottom, a.rect.bottom);
            }
            return Integer.compare(Math.abs(a.rect.centerX() - targetX), Math.abs(b.rect.centerX() - targetX));
        });
    }

    private static void recycleCandidates(List<FocusCandidate> list) {
        if (list == null) {
            return;
        }
        for (FocusCandidate c : list) {
            if (c != null && c.node != null) {
                try {
                    c.node.recycle();
                } catch (Throwable ignored) {
                }
            }
        }
        list.clear();
    }

    private void dispatchPosterFocusRescueSwipe(boolean upward) {
        float x = screenW * 0.5f;
        float startY = upward ? screenH * 0.55f : screenH * 0.44f;
        float endY = upward ? screenH * 0.44f : screenH * 0.55f;
        Path p = new Path();
        p.moveTo(x, startY);
        p.lineTo(x, endY);
        GestureDescription.StrokeDescription stroke = new GestureDescription.StrokeDescription(p, 0L, 145L);
        dispatchGesture(new GestureDescription.Builder().addStroke(stroke).build(), null, null);
    }

    // =========================================================================
    // Player Prompt ("还在吗？" Interrupter) Detection & Control
    // =========================================================================

    private List<Rect> findActivePlayerPromptButtons() {
        List<Rect> results = new ArrayList<>();
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return results;
        }
        try {
            List<Rect> interrupterBtns = new ArrayList<>();
            List<Rect> genericPromptBtns = new ArrayList<>();
            for (AccessibilityNodeInfo root : roots) {
                collectPlayerPromptButtons(root, 0, new int[]{240}, interrupterBtns, genericPromptBtns);
            }
            results.addAll(!interrupterBtns.isEmpty() ? interrupterBtns : genericPromptBtns);
            Collections.sort(results, (a, b) -> {
                if (Math.abs(a.top - b.top) > 20) {
                    return Integer.compare(a.top, b.top);
                }
                return Integer.compare(a.left, b.left);
            });
        } finally {
            recycleAll(roots);
        }
        return results;
    }

    private void collectPlayerPromptButtons(AccessibilityNodeInfo node, int depth, int[] budget,
                                            List<Rect> interrupterBtns, List<Rect> genericBtns) {
        if (node == null || depth > MAX_TREE_DEPTH || budget[0] <= 0) {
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

        int count = Math.min(node.getChildCount(), MAX_CHILDREN_PER_NODE);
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
            if (inPlayerActivity) {
                currentMode = MODE_PLAYBACK;
                showHud("🎬 已恢复观影按键模式");
            } else {
                currentMode = MODE_NATIVE_FOCUS;
                scheduleNativeFocusSync(true);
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
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return;
        }
        try {
            AccessibilityNodeInfo list = null;
            for (AccessibilityNodeInfo r : roots) {
                list = findEpisodeListNode(r, 0, new int[]{240});
                if (list != null) {
                    break;
                }
            }
            if (list == null || list.getChildCount() == 0) {
                if (list != null) {
                    list.recycle();
                }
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
            recycleAll(roots);
        }
    }

    private boolean hasNodeIdBounded(AccessibilityNodeInfo node, String targetId, int depth, int[] budget) {
        if (node == null || depth > MAX_TREE_DEPTH || budget[0] <= 0) {
            return false;
        }
        budget[0]--;
        String id = node.getViewIdResourceName();
        if (id != null && id.contains(targetId)) {
            return true;
        }
        int count = Math.min(node.getChildCount(), MAX_CHILDREN_PER_NODE);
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
        if (node == null || depth > MAX_TREE_DEPTH || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        String id = node.getViewIdResourceName();
        if ("android:id/list".equals(id)) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = Math.min(node.getChildCount(), MAX_CHILDREN_PER_NODE);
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
        if (node == null || depth > 8) {
            return false;
        }
        CharSequence descCs = node.getContentDescription();
        if (descCs != null) {
            String d = descCs.toString();
            if ("播放剧集".equals(d) || "Play Episode".equalsIgnoreCase(d) || "Play".equalsIgnoreCase(d)) {
                return true;
            }
        }
        int count = Math.min(node.getChildCount(), 16);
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
        if (node == null || depth > 8) {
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
        int count = Math.min(node.getChildCount(), 16);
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
        int count = Math.min(card.getChildCount(), 16);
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
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return null;
        }
        try {
            for (AccessibilityNodeInfo root : roots) {
                Rect found = searchBoundsByIdOrDesc(root, idToken, descZh, descEn, 0, new int[]{240});
                if (found != null) {
                    return found;
                }
            }
            return null;
        } finally {
            recycleAll(roots);
        }
    }

    private Rect searchBoundsByIdOrDesc(AccessibilityNodeInfo node, String idToken, String descZh, String descEn,
                                        int depth, int[] budget) {
        if (node == null || depth > MAX_TREE_DEPTH || budget[0] <= 0) {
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
        int count = Math.min(node.getChildCount(), MAX_CHILDREN_PER_NODE);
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
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return null;
        }
        try {
            for (AccessibilityNodeInfo root : roots) {
                Rect found = searchBoundsByText(root, textZh, textEn, 0, new int[]{260});
                if (found != null) {
                    return found;
                }
            }
            return null;
        } finally {
            recycleAll(roots);
        }
    }

    private Rect searchBoundsByText(AccessibilityNodeInfo node, String textZh, String textEn,
                                    int depth, int[] budget) {
        if (node == null || depth > MAX_TREE_DEPTH || budget[0] <= 0) {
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
        int count = Math.min(node.getChildCount(), MAX_CHILDREN_PER_NODE);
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
        List<AccessibilityNodeInfo> roots = collectNetflixApplicationRoots();
        if (roots.isEmpty()) {
            return;
        }
        try {
            for (AccessibilityNodeInfo root : roots) {
                AccessibilityNodeInfo edit = findEditTextBounded(root, 0, new int[]{240});
                if (edit != null) {
                    Bundle args = new Bundle();
                    args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, query);
                    edit.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args);
                    edit.recycle();
                    showHud("🔍 已填入搜索词: " + query);
                    return;
                }
            }
        } finally {
            recycleAll(roots);
        }
    }

    private AccessibilityNodeInfo findEditTextBounded(AccessibilityNodeInfo node, int depth, int[] budget) {
        if (node == null || depth > MAX_TREE_DEPTH || budget[0] <= 0) {
            return null;
        }
        budget[0]--;
        CharSequence cls = node.getClassName();
        if (cls != null && cls.toString().contains("EditText")) {
            return AccessibilityNodeInfo.obtain(node);
        }
        int count = Math.min(node.getChildCount(), MAX_CHILDREN_PER_NODE);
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

    private void scheduleDiagFlush() {
        if (!debugTelemetryEnabled) {
            return;
        }
        handler.removeCallbacks(flushDiagTask);
        handler.postDelayed(flushDiagTask, 220L);
    }

    private void flushDiagnosticsAsync() {
        final Properties p = new Properties();
        p.setProperty("netflix_fg", Boolean.toString(netflixForeground));
        p.setProperty("mode", Integer.toString(currentMode));
        p.setProperty("in_player", Boolean.toString(inPlayerActivity));
        p.setProperty("has_focus", Boolean.toString(hasNativeFocus));
        p.setProperty("fallback_target", Boolean.toString(usingFallbackHighlightTarget));
        p.setProperty("focus_rect", String.format(java.util.Locale.US, "[%.0f,%.0f][%.0f,%.0f]",
                nativeFocusRect.left, nativeFocusRect.top, nativeFocusRect.right, nativeFocusRect.bottom));
        p.setProperty("focus_id", diagFocusId);
        p.setProperty("focus_cls", diagFocusCls);
        p.setProperty("zone", Integer.toString(lastKnownFocusZone));
        p.setProperty("win_count", Integer.toString(diagNetflixWinCount));
        p.setProperty("last_event", diagLastEvent);
        p.setProperty("last_rescue", diagLastRescue);
        p.setProperty("overlay_added", Boolean.toString(overlayAdded));
        p.setProperty("updated_at", Long.toString(System.currentTimeMillis()));
        final File f = new File(VpnConfigManager.getVpnDir(this), "remote_diag.properties");
        try {
            diagIoExecutor.execute(() -> VpnConfigManager.saveProps(f, p));
        } catch (Throwable ignored) {
        }
    }

    private static String shorten(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(s.length() - max);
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
                float boxH = 46f;
                // Center horizontally in the top header band so top-right Download/Notification icons stay uncovered
                float left = Math.max(20f, (screenW - boxW) * 0.5f);
                float top = 16f;
                tmpRect.set(left, top, left + boxW, top + boxH);
                canvas.drawRoundRect(tmpRect, 12f, 12f, hudBg);
                canvas.drawRoundRect(tmpRect, 12f, 12f, hudBorder);
                canvas.drawText(hudText, left + padX, top + 31f, hudTextPaint);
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
