package com.z7x.netflixcompanion;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.NetworkRequest;
import android.net.VpnService;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import hev.htproxy.TProxyService;

public class Z7xVpnService extends VpnService {
    private static final String TAG = "Z7xVpn";
    public static final String ACTION_START = "com.z7x.netflixcompanion.VPN_START";
    public static final String ACTION_STOP = "com.z7x.netflixcompanion.VPN_STOP";
    public static final String ACTION_RELOAD = "com.z7x.netflixcompanion.VPN_RELOAD";
    public static final String ACTION_STR_WAKE = "com.z7x.netflixcompanion.VPN_STR_WAKE";
    public static final String ACTION_HEAL_ACC = "com.z7x.netflixcompanion.VPN_HEAL_ACC";

    private static final String ACTION_XGIMI_STR_OFF = "xgimi.intent.action.STR_OFF";
    private static final String ACTION_XGIMI_STR_ON = "xgimi.intent.action.STR_ON";

    private static final String CHANNEL_ID = "z7x_vpn_channel";
    private static final int NOTIF_ID = 1001;

    private static volatile boolean tunnelRunningStatic = false;

    public static boolean isTunnelActive() {
        return tunnelRunningStatic;
    }

    private final Object lock = new Object();
    private final Object accHealLock = new Object();
    private final java.util.concurrent.atomic.AtomicBoolean accHealRunning = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final long serviceCreatedAt = System.currentTimeMillis();
    private volatile long lastAccHealAt = 0L;
    private volatile boolean active = false;
    private volatile boolean sleepingInStr = false;
    private volatile long lastWakeFlushAt = 0L;
    private volatile int appliedAllowedCount = 0;
    private volatile String appliedAllowedSig = "";
    private volatile String lastRollbackNotice = "";
    private volatile long lastRollbackTs = 0L;
    private ParcelFileDescriptor tunPfd;
    private Process mihomoProcess;
    private int mihomoPid = -1;
    private Thread watchdogThread;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private BroadcastReceiver strReceiver;
    private ConnectivityManager.NetworkCallback wifiCallback;

    @Override
    public void onCreate() {
        super.onCreate();
        ensureForegroundNotification("专属分流隧道准备中...");
        registerStrAndWifiMonitors();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : null;
        if (ACTION_STOP.equals(action)) {
            stopTunnelAsync();
            return START_NOT_STICKY;
        }
        if (ACTION_STR_WAKE.equals(action)) {
            ensureForegroundNotification("Netflix 极简分应用隧道已从待机唤醒");
            triggerStrWakeFlushAsync("STR_ON intent");
            return START_STICKY;
        }
        if (ACTION_HEAL_ACC.equals(action)) {
            ensureForegroundNotification("Netflix 极简分应用隧道运行中");
            triggerSelfHealAccessibilityAsync("manual-heal", true);
            return START_STICKY;
        }
        ensureForegroundNotification("Netflix 极简分应用隧道运行中");
        final boolean forceReload = ACTION_RELOAD.equals(action);
        new Thread(() -> startOrReloadTunnel(forceReload), "z7x-vpn-starter").start();
        return START_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        // When Android 9 Always-On VPN binds android.net.VpnService on boot or respawn,
        // automatically bring up the tunnel even if onStartCommand hasn't run yet.
        if (intent != null && SERVICE_INTERFACE.equals(intent.getAction())) {
            ensureForegroundNotification("Netflix 系统托管隧道运行中");
            new Thread(() -> startOrReloadTunnel(false), "z7x-vpn-alwayson").start();
        }
        return super.onBind(intent);
    }

    @Override
    public void onRevoke() {
        Log.w(TAG, "VPN permission revoked by system or another VPN app");
        stopTunnelInternal();
        stopSelf();
        super.onRevoke();
    }

    @Override
    public void onDestroy() {
        unregisterStrAndWifiMonitors();
        stopTunnelInternal();
        super.onDestroy();
    }

    private void registerStrAndWifiMonitors() {
        if (strReceiver == null) {
            strReceiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null || intent.getAction() == null) {
                        return;
                    }
                    String act = intent.getAction();
                    if (ACTION_XGIMI_STR_OFF.equals(act) || Intent.ACTION_SCREEN_OFF.equals(act)) {
                        Log.i(TAG, "Entering XGIMI STR standby (" + act + "); releasing wake/wifi locks cleanly");
                        sleepingInStr = true;
                        releaseLocks();
                    } else if (ACTION_XGIMI_STR_ON.equals(act) || Intent.ACTION_SCREEN_ON.equals(act)) {
                        Log.i(TAG, "Waking from XGIMI STR standby (" + act + ")");
                        triggerStrWakeFlushAsync(act);
                    }
                }
            };
            IntentFilter filter = new IntentFilter();
            filter.addAction(ACTION_XGIMI_STR_OFF);
            filter.addAction(ACTION_XGIMI_STR_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            try {
                registerReceiver(strReceiver, filter);
            } catch (Throwable t) {
                Log.w(TAG, "registerReceiver failed", t);
            }
        }

        if (wifiCallback == null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    NetworkRequest req = new NetworkRequest.Builder()
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                            .build();
                    wifiCallback = new ConnectivityManager.NetworkCallback() {
                        @Override
                        public void onAvailable(Network network) {
                            // When Wi-Fi reconnects 2-6s after STR wakeup, flush stale overnight sockets & re-probe nodes
                            if (active) {
                                triggerStrWakeFlushAsync("NetworkAvailable");
                            }
                        }
                    };
                    cm.registerNetworkCallback(req, wifiCallback);
                }
            } catch (Throwable t) {
                Log.w(TAG, "registerNetworkCallback failed", t);
            }
        }
    }

    private void unregisterStrAndWifiMonitors() {
        if (strReceiver != null) {
            try {
                unregisterReceiver(strReceiver);
            } catch (Throwable ignored) {
            }
            strReceiver = null;
        }
        if (wifiCallback != null) {
            try {
                ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
                if (cm != null) {
                    cm.unregisterNetworkCallback(wifiCallback);
                }
            } catch (Throwable ignored) {
            }
            wifiCallback = null;
        }
    }

    private void triggerStrWakeFlushAsync(final String reason) {
        final boolean wasSleeping = sleepingInStr;
        sleepingInStr = false;
        long now = System.currentTimeMillis();
        if (!wasSleeping && (now - lastWakeFlushAt < 5000L)) {
            return;
        }
        lastWakeFlushAt = now;
        new Thread(() -> {
            if (active) {
                acquireLocks();
            }
            if (!active || !isMihomoAlive() || !TProxyService.TProxyIsRunning()) {
                Log.i(TAG, "STR wake (" + reason + "): restarting tunnel");
                startOrReloadTunnel(true);
                return;
            }
            Log.i(TAG, "STR wake (" + reason + "): flushing stale overnight sockets & refreshing best node");
            MihomoApiClient.closeAllConnections(Z7xVpnService.this);
            MihomoApiClient.triggerGroupDelayTest(Z7xVpnService.this);
            triggerSelfHealAccessibilityAsync("str-wake:" + reason, false);
            writeStatus(true, "运行中");
        }, "z7x-str-wake").start();
    }

    private void startOrReloadTunnel(boolean forceReload) {
        synchronized (lock) {
            VpnConfigManager.importFromTempIfPresent(this);
            if (!VpnConfigManager.hasMihomoConfig(this)) {
                Log.w(TAG, "mihomo.yaml missing; waiting for node config import");
                writeStatus(false, "未导入节点配置");
                return;
            }
            if (active && !forceReload && isMihomoAlive() && TProxyService.TProxyIsRunning()) {
                return;
            }
            if (active) {
                stopTunnelInternal();
            }

            acquireLocks();
            try {
                VpnConfigManager.ensureHevConfig(this);
                VpnConfigManager.ensureControllerSecretInConfig(this);

                // Validate per-app whitelist BEFORE starting Mihomo or establishing TUN:
                // Never fall back to global proxy (addDisallowedApplication) when whitelist has 0 installed apps.
                Builder builder = new Builder()
                        .setSession("Netflix-TV-Companion")
                        .setMtu(1500)
                        .addAddress("10.233.233.1", 30)
                        .addRoute("0.0.0.0", 0)
                        .addDnsServer("10.233.233.2");

                Set<String> allowedApps = VpnConfigManager.getAllowedApps(this);
                Set<String> actuallyApplied = new LinkedHashSet<>();
                String selfPkg = getPackageName();
                for (String pkg : allowedApps) {
                    if (pkg == null || pkg.isEmpty() || pkg.equals(selfPkg)) {
                        continue;
                    }
                    if (addAppIfInstalled(builder, pkg)) {
                        actuallyApplied.add(pkg);
                    }
                }
                int allowedCount = actuallyApplied.size();
                if (allowedCount == 0) {
                    Log.w(TAG, "No installed apps matched allowed_apps whitelist; refusing to start global VPN");
                    appliedAllowedCount = 0;
                    appliedAllowedSig = "";
                    writeStatus(false, "白名单中无已安装应用，请重新勾选");
                    releaseLocks();
                    return;
                }

                long launchedGen = VpnConfigManager.getActiveConfigGeneration(this);
                if (!startMihomoProcess()) {
                    // Auto-rollback ONLY if this exact launched generation is still unconfirmed
                    if (VpnConfigManager.restoreBackupIfPendingGen(this, launchedGen)) {
                        Log.w(TAG, "Unconfirmed config gen=" + launchedGen + " failed to start; rolled back to last-known-good backup");
                        lastRollbackNotice = "新导入配置启动失败，已自动回滚至上一份可用配置";
                        lastRollbackTs = System.currentTimeMillis();
                        VpnConfigManager.ensureControllerSecretInConfig(this);
                        if (!startMihomoProcess()) {
                            appliedAllowedCount = 0;
                            appliedAllowedSig = "";
                            writeStatus(false, "代理核心启动失败");
                            releaseLocks();
                            return;
                        }
                    } else {
                        appliedAllowedCount = 0;
                        appliedAllowedSig = "";
                        writeStatus(false, "代理核心启动失败");
                        releaseLocks();
                        return;
                    }
                } else {
                    VpnConfigManager.confirmConfigHealthyIfGen(this, launchedGen);
                }

                // Restore remembered node selection if present
                String savedNode = VpnConfigManager.getSelectedNode(this);
                if (!savedNode.isEmpty()) {
                    MihomoApiClient.selectNode(this, savedNode);
                }

                tunPfd = builder.establish();
                if (tunPfd == null) {
                    Log.e(TAG, "VpnService.Builder.establish() returned null");
                    stopMihomoProcess();
                    appliedAllowedCount = 0;
                    appliedAllowedSig = "";
                    writeStatus(false, "尚未授予 VPN 权限");
                    releaseLocks();
                    return;
                }

                boolean started = TProxyService.TProxyStartService(
                        VpnConfigManager.getHevConfigFile(this).getAbsolutePath(),
                        tunPfd.getFd()
                );
                if (!started) {
                    Log.e(TAG, "TProxyStartService returned false");
                    closeTun();
                    stopMihomoProcess();
                    appliedAllowedCount = 0;
                    appliedAllowedSig = "";
                    writeStatus(false, "TUN 桥接启动失败");
                    releaseLocks();
                    return;
                }

                appliedAllowedCount = allowedCount;
                appliedAllowedSig = VpnConfigManager.formatAllowedAppsSignature(actuallyApplied);
                active = true;
                tunnelRunningStatic = true;
                writeStatus(true, "运行中");
                startWatchdogLocked();
                Log.i(TAG, "Z7x Per-App VPN started cleanly (allowedApps=" + allowedCount + ")");
                // Give normal boot binding 2.5s first; if Android 9 left NetflixRemoteService DEAD, self-heal it
                new Thread(() -> {
                    try {
                        Thread.sleep(2500L);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                    triggerSelfHealAccessibilityAsync("vpn-started", false);
                }, "z7x-acc-check").start();
            } catch (Exception e) {
                Log.e(TAG, "Failed starting tunnel", e);
                stopTunnelInternal();
                writeStatus(false, "异常: " + e.getMessage());
            }
        }
    }

    private boolean addAppIfInstalled(Builder builder, String pkg) {
        try {
            getPackageManager().getPackageInfo(pkg, 0);
            builder.addAllowedApplication(pkg);
            return true;
        } catch (PackageManager.NameNotFoundException e) {
            return false;
        }
    }

    private boolean startMihomoProcess() {
        stopMihomoProcess();
        File bin = new File(getApplicationInfo().nativeLibraryDir, "libmihomo.so");
        if (!bin.exists()) {
            Log.e(TAG, "libmihomo.so not found in " + bin.getAbsolutePath());
            return false;
        }
        File vpnDir = VpnConfigManager.getVpnDir(this);
        File cfg = VpnConfigManager.getMihomoConfigFile(this);
        File logFile = new File(vpnDir, "mihomo.log");

        try {
            ProcessBuilder pb = new ProcessBuilder(
                    bin.getAbsolutePath(),
                    "-d", vpnDir.getAbsolutePath(),
                    "-f", cfg.getAbsolutePath()
            );
            pb.directory(vpnDir);
            pb.redirectErrorStream(true);
            pb.redirectOutput(logFile);
            Map<String, String> env = pb.environment();
            // Tight Go memory cap for 2 GB RAM projectors: prevents 44 MB heap spikes during 1080p trailer bursts
            env.put("GOMEMLIMIT", "22MiB");
            env.put("GOGC", "35");
            env.put("SAFE_PATHS", vpnDir.getAbsolutePath());

            mihomoProcess = pb.start();
            mihomoPid = extractPid(mihomoProcess);

            // Wait up to 3.5s for local SOCKS5 port 18798 to listen
            long deadline = System.currentTimeMillis() + 3500L;
            while (System.currentTimeMillis() < deadline) {
                if (!isMihomoAlive()) {
                    Log.e(TAG, "libmihomo.so exited prematurely");
                    return false;
                }
                try (Socket s = new Socket()) {
                    s.connect(new InetSocketAddress("127.0.0.1", VpnConfigManager.SOCKS_PORT), 200);
                    return true;
                } catch (IOException ignored) {
                    Thread.sleep(120L);
                }
            }
            Log.e(TAG, "Timed out waiting for Mihomo SOCKS port");
            stopMihomoProcess();
            return false;
        } catch (Exception e) {
            Log.e(TAG, "Error launching libmihomo.so", e);
            stopMihomoProcess();
            return false;
        }
    }

    private void startWatchdogLocked() {
        if (watchdogThread != null && watchdogThread.isAlive()) {
            return;
        }
        watchdogThread = new Thread(() -> {
            while (active) {
                try {
                    Thread.sleep(4000L);
                    if (!active) {
                        break;
                    }
                    synchronized (lock) {
                        if (!active) {
                            break;
                        }
                        if (!isMihomoAlive()) {
                            Log.w(TAG, "Watchdog detected mihomo exit; respawning immediately");
                            if (startMihomoProcess()) {
                                String saved = VpnConfigManager.getSelectedNode(Z7xVpnService.this);
                                if (!saved.isEmpty()) {
                                    MihomoApiClient.selectNode(Z7xVpnService.this, saved);
                                }
                            }
                        }
                        writeStatus(active && isMihomoAlive() && TProxyService.TProxyIsRunning(), "运行中");
                    }
                    if (!NetflixRemoteService.isServiceAlive()) {
                        triggerSelfHealAccessibilityAsync("watchdog", false);
                    }
                } catch (InterruptedException e) {
                    break;
                } catch (Exception e) {
                    Log.w(TAG, "Watchdog tick error", e);
                }
            }
        }, "z7x-vpn-watchdog");
        watchdogThread.setDaemon(true);
        watchdogThread.start();
    }

    private void stopTunnelAsync() {
        new Thread(() -> {
            stopTunnelInternal();
            stopForeground(true);
            stopSelf();
        }, "z7x-vpn-stopper").start();
    }

    private void stopTunnelInternal() {
        synchronized (lock) {
            active = false;
            tunnelRunningStatic = false;
            if (watchdogThread != null) {
                watchdogThread.interrupt();
                watchdogThread = null;
            }
            try {
                if (TProxyService.TProxyIsRunning()) {
                    TProxyService.TProxyStopService();
                }
            } catch (Throwable t) {
                Log.w(TAG, "TProxyStopService error", t);
            }
            closeTun();
            stopMihomoProcess();
            appliedAllowedCount = 0;
            appliedAllowedSig = "";
            writeStatus(false, "已停止");
            releaseLocks();
        }
    }

    private void closeTun() {
        if (tunPfd != null) {
            try {
                tunPfd.close();
            } catch (IOException ignored) {
            }
            tunPfd = null;
        }
    }

    private void stopMihomoProcess() {
        if (mihomoProcess != null) {
            try {
                mihomoProcess.destroy();
            } catch (Throwable ignored) {
            }
            mihomoProcess = null;
        }
        mihomoPid = -1;
    }

    private boolean isMihomoAlive() {
        if (mihomoProcess == null) {
            return false;
        }
        try {
            mihomoProcess.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    private static int extractPid(Process p) {
        if (p == null) {
            return -1;
        }
        try {
            Field f = p.getClass().getDeclaredField("pid");
            f.setAccessible(true);
            return f.getInt(p);
        } catch (Throwable ignored) {
        }
        Matcher m = Pattern.compile("pid=(\\d+)").matcher(p.toString());
        if (m.find()) {
            try {
                return Integer.parseInt(m.group(1));
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    private void writeStatus(boolean running, String message) {
        Properties p = new Properties();
        p.setProperty("running", Boolean.toString(running));
        p.setProperty("message", message == null ? "" : message);
        p.setProperty("updated_at", Long.toString(System.currentTimeMillis()));
        p.setProperty("acc_alive", Boolean.toString(NetflixRemoteService.isServiceAlive()));
        p.setProperty("applied_allowed_count", Integer.toString(running ? appliedAllowedCount : 0));
        p.setProperty("applied_allowed_sig", running ? appliedAllowedSig : "");
        if (lastRollbackTs > 0L && !lastRollbackNotice.isEmpty()) {
            p.setProperty("rollback_ts", Long.toString(lastRollbackTs));
            p.setProperty("rollback_notice", lastRollbackNotice);
        }

        long selfRssKb = VpnConfigManager.readProcessRssKb(-1);
        long coreRssKb = mihomoPid > 0 ? VpnConfigManager.readProcessRssKb(mihomoPid) : 0L;
        p.setProperty("total_rss_kb", Long.toString(selfRssKb + coreRssKb));
        p.setProperty("self_rss_kb", Long.toString(selfRssKb));
        p.setProperty("core_rss_kb", Long.toString(coreRssKb));

        if (running) {
            try {
                long[] stats = TProxyService.TProxyGetStats();
                if (stats != null && stats.length >= 4) {
                    p.setProperty("tx_bytes", Long.toString(stats[1]));
                    p.setProperty("rx_bytes", Long.toString(stats[3]));
                }
            } catch (Throwable ignored) {
            }
            try {
                MihomoApiClient.ProxyGroupInfo info = MihomoApiClient.fetchProxyGroup(this);
                String activeNode = info.current;
                if ("⚡ 自动优选".equals(activeNode) && !info.autoResolvedNow.isEmpty()) {
                    activeNode = "⚡ 自动优选 (" + info.autoResolvedNow + ")";
                }
                p.setProperty("active_node", activeNode);
            } catch (Throwable ignored) {
            }
        }
        VpnConfigManager.saveProps(VpnConfigManager.getStatusFile(this), p);
    }

    private void triggerSelfHealAccessibilityAsync(final String reason, final boolean forceNow) {
        if (NetflixRemoteService.isServiceAlive()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!forceNow && (now - serviceCreatedAt < 2500L)) {
            return;
        }
        long cooldown = forceNow ? 3000L : 15_000L;
        if (now - lastAccHealAt < cooldown) {
            return;
        }
        if (!accHealRunning.compareAndSet(false, true)) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                maybeSelfHealAccessibility(reason, forceNow);
            } finally {
                accHealRunning.set(false);
            }
        }, "z7x-acc-rebind");
        t.setDaemon(true);
        t.start();
    }

    /**
     * Self-heals Android 9's notorious AccessibilityManagerService `DEAD` zombie connection bug:
     * when `:vpn` is killed during STR standby or LMK and respawned by Always-On VPN, Android 9
     * leaves `NetflixRemoteService` listed in `enabled_accessibility_services` yet stuck in `DEAD`
     * state without rebinding. If `WRITE_SECURE_SETTINGS` was granted once via ADB, toggle ONLY our
     * own component entry (preserving OEM services like `com.xgimi.duertts`) to trigger an instant rebind.
     *
     * Invariant: ALWAYS runs on an uninterruptible dedicated thread and restores `fullComp` inside
     * `finally`, so a concurrent VPN reload (`watchdogThread.interrupt()`) can NEVER leave our
     * component stripped from `enabled_accessibility_services`.
     */
    private void maybeSelfHealAccessibility(String reason, boolean forceNow) {
        if (NetflixRemoteService.isServiceAlive()) {
            return;
        }
        long now = System.currentTimeMillis();
        if (!forceNow && (now - serviceCreatedAt < 2500L)) {
            return;
        }
        long cooldown = forceNow ? 3000L : 15_000L;
        if (now - lastAccHealAt < cooldown) {
            return;
        }
        if (checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            return;
        }

        synchronized (accHealLock) {
            if (NetflixRemoteService.isServiceAlive()) {
                return;
            }
            long curNow = System.currentTimeMillis();
            if (curNow - lastAccHealAt < cooldown) {
                return;
            }
            ContentResolver cr = getContentResolver();
            int accEnabledFlag = 0;
            try {
                accEnabledFlag = Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0);
            } catch (Throwable ignored) {
            }
            String currentList = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            String fullComp = getPackageName() + "/" + NetflixRemoteService.class.getName();
            String shortComp = getPackageName() + "/." + NetflixRemoteService.class.getSimpleName();
            if (accEnabledFlag != 1 || TextUtils.isEmpty(currentList)) {
                // Never forcibly enable accessibility if the user intentionally turned it off
                return;
            }

            boolean oursListed = false;
            StringBuilder others = new StringBuilder();
            for (String entry : currentList.split(":")) {
                String trimmed = entry.trim();
                if (trimmed.isEmpty()) {
                    continue;
                }
                if (fullComp.equalsIgnoreCase(trimmed) || shortComp.equalsIgnoreCase(trimmed)) {
                    oursListed = true;
                } else {
                    if (others.length() > 0) {
                        others.append(':');
                    }
                    others.append(trimmed);
                }
            }
            if (!oursListed) {
                return;
            }

            lastAccHealAt = curNow;
            Log.w(TAG, "Detected DEAD AccessibilityService (" + reason + "); self-healing rebind while preserving other services");
            boolean removedTemporarily = false;
            try {
                String withoutOurs = others.toString();
                if (withoutOurs.isEmpty()) {
                    Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "");
                    Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0);
                } else {
                    Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, withoutOurs);
                }
                removedTemporarily = true;
                Thread.sleep(450L);
            } catch (Throwable t) {
                Log.w(TAG, "Accessibility self-heal sleep interrupted", t);
            } finally {
                if (removedTemporarily) {
                    try {
                        restoreOursInAccessibilitySettings(cr, fullComp, shortComp);
                    } catch (Throwable t) {
                        Log.e(TAG, "Failed restoring accessibility entry in finally", t);
                    }
                }
            }

            try {
                Thread.sleep(900L);
                Log.i(TAG, "Accessibility self-heal completed (" + reason + "): alive=" + NetflixRemoteService.isServiceAlive());
                if (active) {
                    writeStatus(true, "运行中");
                }
            } catch (Throwable ignored) {
            }
        }
    }

    private static void restoreOursInAccessibilitySettings(ContentResolver cr, String fullComp, String shortComp) {
        String refreshed = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        StringBuilder rebuilt = new StringBuilder();
        if (!TextUtils.isEmpty(refreshed)) {
            for (String entry : refreshed.split(":")) {
                String trimmed = entry.trim();
                if (!trimmed.isEmpty()
                        && !fullComp.equalsIgnoreCase(trimmed)
                        && !shortComp.equalsIgnoreCase(trimmed)) {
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
        rebuilt.append(fullComp);
        Settings.Secure.putString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, rebuilt.toString());
        Settings.Secure.putInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 1);
    }

    private void acquireLocks() {
        try {
            if (wakeLock == null) {
                PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "z7x:vpn_wakelock");
                    wakeLock.setReferenceCounted(false);
                }
            }
            if (wakeLock != null && !wakeLock.isHeld()) {
                wakeLock.acquire();
            }
            if (wifiLock == null) {
                WifiManager wm = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
                if (wm != null) {
                    wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "z7x:vpn_wifilock");
                    wifiLock.setReferenceCounted(false);
                }
            }
            if (wifiLock != null && !wifiLock.isHeld()) {
                wifiLock.acquire();
            }
        } catch (Throwable t) {
            Log.w(TAG, "Lock acquire warning", t);
        }
    }

    private void releaseLocks() {
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Throwable ignored) {
        }
    }

    private void ensureForegroundNotification(String statusText) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (nm != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel ch = new NotificationChannel(
                    CHANNEL_ID,
                    "Z7X Netflix 专属隧道",
                    NotificationManager.IMPORTANCE_LOW
            );
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }
        Intent openUi = new Intent(this, MainActivity.class);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openUi, PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder nb = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        Notification notif = nb
                .setContentTitle("Z7X Netflix 伴侣")
                .setContentText(statusText)
                .setSmallIcon(android.R.drawable.ic_lock_lock)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        startForeground(NOTIF_ID, notif);
    }
}
