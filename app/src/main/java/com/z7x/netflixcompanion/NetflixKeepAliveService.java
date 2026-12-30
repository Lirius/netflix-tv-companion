package com.z7x.netflixcompanion;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.content.ContentResolver;
import android.content.Context;
import android.content.pm.PackageManager;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;

import java.io.IOException;
import java.io.InputStream;

/**
 * Ultra-tiny (~3 MB PSS), zero-event, zero-UI LMK resurrection guardian running in `:guard`.
 *
 * Why this exists (verified empirically on 2 GB RAM XGIMI Z7X / GMUI 6.11 Android 9):
 * 1) When browsing multiple Netflix Show Details pages that auto-play 1080p video trailers,
 *    Netflix spawns 3 isolated media processes + ~220 MB hardware codec buffers, briefly pushing
 *    free+cached RAM below MStar `lmkd`'s `adj=1` (`oom_score_adj=100`, 50,000 pages = 195 MB)
 *    watermark, which kills the largest `adj=100` user process (`:vpn`).
 * 2) Domestic projector ROMs (e.g. XGIMI `BlackListService` `auto_start.cfg`) block standard
 *    Android `START_STICKY` and `Always-On VPN` background restarts after an LMK kill, while
 *    allowing `AccessibilityManagerService` (`system_server`) rebinds.
 * 3) Because `:guard` has zero Views, zero JNI, and receives zero `AccessibilityEvent`s, its PSS
 *    (~3 MB) sits well below OEM background services in the `adj=100` bucket and survives LMK.
 *    It blocks at 0.00% CPU on `:vpn`'s abstract Unix domain socket (`SO_PEERCRED`-verified);
 *    the instant the kernel closes `:vpn`'s fd on `SIGKILL`, `read()` returns EOF (-1) and
 *    `:guard` toggles `NetflixRemoteService` in `Settings.Secure` to resurrect both
 *    `NetflixRemoteService` and `Z7xVpnService` within ~1.5 seconds.
 */
public class NetflixKeepAliveService extends AccessibilityService {
    private static final String TAG = "Z7xGuard";
    private static final long MIN_HEAL_INTERVAL_MS = 6000L;

    private volatile boolean running = false;
    private volatile LocalSocket activeSocket = null;
    private Thread watcherThread;
    private long lastHealUptime = 0L;

    public static String getLivenessSocketName() {
        return "z7x_vpn_liveness_" + Process.myUid();
    }

    /**
     * Automatically adds `NetflixKeepAliveService` to `enabled_accessibility_services` alongside
     * `NetflixRemoteService` when `WRITE_SECURE_SETTINGS` has been granted via ADB.
     */
    public static void ensureGuardEnabledIfPermitted(Context context) {
        if (context == null) {
            return;
        }
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS)
                != PackageManager.PERMISSION_GRANTED) {
            return;
        }
        try {
            ContentResolver cr = context.getContentResolver();
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) {
                return;
            }
            String cur = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (TextUtils.isEmpty(cur)) {
                return;
            }
            String pkg = context.getPackageName();
            String remoteFull = pkg + "/" + NetflixRemoteService.class.getName();
            String remoteShort = pkg + "/." + NetflixRemoteService.class.getSimpleName();
            String guardFull = pkg + "/" + NetflixKeepAliveService.class.getName();
            String guardShort = pkg + "/." + NetflixKeepAliveService.class.getSimpleName();

            boolean hasRemote = false;
            boolean hasGuard = false;
            for (String entry : cur.split(":")) {
                String t = entry.trim();
                if (remoteFull.equalsIgnoreCase(t) || remoteShort.equalsIgnoreCase(t)) {
                    hasRemote = true;
                } else if (guardFull.equalsIgnoreCase(t) || guardShort.equalsIgnoreCase(t)) {
                    hasGuard = true;
                }
            }
            if (hasRemote && !hasGuard) {
                Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
                        cur + ":" + guardFull);
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        running = true;
        startSocketWatcher();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        // Intentional no-op (accessibilityEventTypes="")
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public void onDestroy() {
        running = false;
        closeActiveSocket();
        if (watcherThread != null) {
            watcherThread.interrupt();
            watcherThread = null;
        }
        super.onDestroy();
    }

    private void closeActiveSocket() {
        LocalSocket s = activeSocket;
        activeSocket = null;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private synchronized void startSocketWatcher() {
        if (watcherThread != null && watcherThread.isAlive()) {
            return;
        }
        watcherThread = new Thread(this::watchVpnProcessLoop, "z7x-guard-eof");
        watcherThread.setDaemon(true);
        watcherThread.start();
    }

    private void watchVpnProcessLoop() {
        final String sockName = getLivenessSocketName();
        final int myUid = Process.myUid();

        while (running) {
            boolean connectedOnce = false;
            LocalSocket sock = new LocalSocket();
            try {
                sock.connect(new LocalSocketAddress(sockName, LocalSocketAddress.Namespace.ABSTRACT));
                if (sock.getPeerCredentials().getUid() != myUid) {
                    sock.close();
                    Thread.sleep(3000L);
                    continue;
                }
                activeSocket = sock;
                connectedOnce = true;
                InputStream in = sock.getInputStream();
                // Blocks in kernel at 0.00% CPU until `:vpn` process terminates (EOF = -1)
                while (running && in.read() != -1) {
                    // Drain any unexpected byte
                }
            } catch (IOException ignored) {
                // `:vpn` socket not currently listening
            } catch (InterruptedException e) {
                break;
            } finally {
                closeActiveSocket();
            }

            if (!running) {
                break;
            }

            try {
                // Wait briefly for any transient trailer codec allocation or package update to settle
                Thread.sleep(connectedOnce ? 950L : 2500L);
            } catch (InterruptedException e) {
                break;
            }
            if (!running) {
                break;
            }

            // Re-probe once: if `:vpn` already came back on its own, simply reconnect
            if (isVpnSocketReachable(sockName, myUid)) {
                continue;
            }

            maybeResurrectRemoteService();
        }
    }

    private static boolean isVpnSocketReachable(String sockName, int expectedUid) {
        try (LocalSocket probe = new LocalSocket()) {
            probe.connect(new LocalSocketAddress(sockName, LocalSocketAddress.Namespace.ABSTRACT));
            return probe.getPeerCredentials().getUid() == expectedUid;
        } catch (IOException e) {
            return false;
        }
    }

    private void maybeResurrectRemoteService() {
        long now = SystemClock.uptimeMillis();
        if (now - lastHealUptime < MIN_HEAL_INTERVAL_MS) {
            return;
        }
        if (checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        ContentResolver cr = getContentResolver();
        int accEnabled = 0;
        try {
            accEnabled = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0);
        } catch (Throwable ignored) {
        }
        String currentList = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (accEnabled != 1 || TextUtils.isEmpty(currentList)) {
            return;
        }

        String pkg = getPackageName();
        String remoteFull = pkg + "/" + NetflixRemoteService.class.getName();
        String remoteShort = pkg + "/." + NetflixRemoteService.class.getSimpleName();

        boolean remoteListed = false;
        StringBuilder withoutRemote = new StringBuilder();
        for (String entry : currentList.split(":")) {
            String trimmed = entry.trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            if (remoteFull.equalsIgnoreCase(trimmed) || remoteShort.equalsIgnoreCase(trimmed)) {
                remoteListed = true;
            } else {
                if (withoutRemote.length() > 0) {
                    withoutRemote.append(':');
                }
                withoutRemote.append(trimmed);
            }
        }
        if (!remoteListed) {
            // User intentionally turned off NetflixRemoteService in Accessibility Settings; respect it
            return;
        }

        lastHealUptime = now;
        Log.w(TAG, "Detected :vpn LMK death; resurrecting NetflixRemoteService + Z7xVpnService");
        boolean stripped = false;
        try {
            Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, withoutRemote.toString());
            stripped = true;
            Thread.sleep(420L);
        } catch (Throwable ignored) {
        } finally {
            if (stripped) {
                try {
                    restoreRemoteInSettings(cr, remoteFull, remoteShort);
                } catch (Throwable t) {
                    Log.e(TAG, "Failed restoring NetflixRemoteService in finally", t);
                }
            }
        }

        try {
            Thread.sleep(1100L);
        } catch (InterruptedException ignored) {
        }
    }

    private static void restoreRemoteInSettings(ContentResolver cr, String remoteFull, String remoteShort) {
        String refreshed = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        StringBuilder rebuilt = new StringBuilder();
        if (!TextUtils.isEmpty(refreshed)) {
            for (String entry : refreshed.split(":")) {
                String trimmed = entry.trim();
                if (!trimmed.isEmpty()
                        && !remoteFull.equalsIgnoreCase(trimmed)
                        && !remoteShort.equalsIgnoreCase(trimmed)) {
                    if (rebuilt.length() > 0) {
                        rebuilt.append(':');
                    }
                    rebuilt.append(trimmed);
                }
            }
        }
        if (rebuilt.length() > 0) {
            rebuilt.append(':');
        }
        rebuilt.append(remoteFull);
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, rebuilt.toString());
        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
    }
}
