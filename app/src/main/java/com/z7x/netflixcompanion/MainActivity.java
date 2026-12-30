package com.z7x.netflixcompanion;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.SearchManager;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.GridLayout;
import android.widget.HorizontalScrollView;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

public class MainActivity extends Activity {
    public static final String EXTRA_OPEN_SEARCH = "open_search";
    public static final String EXTRA_RELOAD_VPN = "reload_vpn";
    private static final int REQ_VPN_PERMISSION = 2001;

    private final Handler handler = new Handler(Looper.getMainLooper());

    private TextView tvVpnBadge;
    private TextView tvMetrics;
    private TextView tvGuardStatus;
    private Button btnAllowedApps;
    private Button btnRemoteKeys;
    private Button btnOpenNetflix;

    private boolean pendingLaunchNetflixAfterVpn = false;
    private boolean releaseUiProcessOnDestroy = false;
    private LanConfigServer activeLanServer;
    private AlertDialog activeQrDialog;
    private String cachedDesiredAllowedSig = null;
    private String cachedInstalledAllowedSig = "";
    private int cachedInstalledAllowedCount = 0;
    private long lastShownRollbackTs = 0L;

    private static final String[][] FEATURED_SHOWS = new String[][]{
            {"怪奇物语 Stranger Things", "80057281"},
            {"三体 3 Body Problem", "81024821"},
            {"双城之战 Arcane", "81435684"},
            {"爱，死亡和机器人", "80174608"},
            {"黑暗荣耀 The Glory", "81519223"},
            {"鱿鱼游戏 Squid Game", "81040344"},
            {"黑镜 Black Mirror", "70264888"},
            {"绝命毒师 Breaking Bad", "70143836"},
            {"赛博朋克：边缘行者", "81054853"},
            {"星期三 Wednesday", "81231974"},
            {"纸钞屋 Money Heist", "80192098"},
            {"幕府将军 / 王冠 The Crown", "80025678"}
    };

    private static final String[] QUICK_SEARCH_TAGS = new String[]{
            "怪奇物语", "三体", "黑暗荣耀", "鱿鱼游戏", "双城之战", "黑镜",
            "动漫", "科幻", "悬疑", "喜剧", "韩国", "日本", "纪录片", "动作",
            "Anime", "Sci-Fi", "Marvel", "4K"
    };

    private final Runnable statusRefreshTask = new Runnable() {
        @Override
        public void run() {
            refreshStatusUi();
            handler.postDelayed(this, 2000L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        VpnConfigManager.importFromTempIfPresent(this);
        setContentView(buildRootLayout());
        handleIncomingIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleIncomingIntent(intent);
    }

    @Override
    protected void onResume() {
        super.onResume();
        // Force fresh PackageManager check on resume in case user installed/uninstalled an app
        cachedDesiredAllowedSig = null;
        if (VpnConfigManager.importFromTempIfPresent(this)) {
            Toast.makeText(this, "✅ 已自动导入最新代理节点配置", Toast.LENGTH_SHORT).show();
            ensureVpnRunning(true);
        } else if (VpnConfigManager.hasMihomoConfig(this)) {
            Properties st = VpnConfigManager.loadProps(VpnConfigManager.getStatusFile(this));
            if (!isVpnStatusFreshAndRunning(st)) {
                ensureVpnRunning(false);
            }
        }
        refreshStatusUi();
        handler.removeCallbacks(statusRefreshTask);
        handler.postDelayed(statusRefreshTask, 1500L);
    }

    private boolean isVpnStatusFreshAndRunning(Properties st) {
        if (!"true".equals(st.getProperty("running", "false"))) {
            return false;
        }
        long updatedAt = parseLong(st.getProperty("updated_at", "0"));
        return updatedAt > 0L && Math.abs(System.currentTimeMillis() - updatedAt) < 15_000L;
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(statusRefreshTask);
        dismissQrDialogAndStopServer();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        dismissQrDialogAndStopServer();
        super.onDestroy();
        if (releaseUiProcessOnDestroy) {
            // All background tunnel & accessibility work lives in `:vpn`; releasing the idle UI process
            // frees ~45 MB PSS on 2 GB projectors so MStar lmkd never starves during Netflix trailer bursts.
            android.os.Process.killProcess(android.os.Process.myPid());
        }
    }

    private void dismissQrDialogAndStopServer() {
        if (activeQrDialog != null && activeQrDialog.isShowing()) {
            try {
                activeQrDialog.dismiss();
            } catch (Throwable ignored) {
            }
        }
        activeQrDialog = null;
        stopLanServer();
    }

    private void stopLanServer() {
        if (activeLanServer != null) {
            activeLanServer.stop();
            activeLanServer = null;
        }
    }

    private void handleIncomingIntent(Intent intent) {
        if (intent == null) {
            return;
        }
        boolean reloadOnly = false;
        if (intent.getBooleanExtra(EXTRA_RELOAD_VPN, false)) {
            intent.removeExtra(EXTRA_RELOAD_VPN);
            ensureVpnRunning(true);
            reloadOnly = true;
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_SEARCH, false)) {
            intent.removeExtra(EXTRA_OPEN_SEARCH);
            reloadOnly = false;
            handler.postDelayed(this::showTvSearchDialog, 180L);
        }
        if (reloadOnly && VpnService.prepare(this) == null) {
            // Headless reload via ADB/deploy script: allow startForegroundService IPC to dispatch, then free UI RAM
            handler.postDelayed(this::finishAndReleaseUiProcess, 600L);
        }
    }

    private void finishAndReleaseUiProcess() {
        releaseUiProcessOnDestroy = true;
        finish();
    }

    private View buildRootLayout() {
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackgroundColor(Color.parseColor("#0F1117"));

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(42), dp(28), dp(42), dp(28));

        // 1. Header Bar
        LinearLayout header = new LinearLayout(this);
        header.setOrientation(LinearLayout.HORIZONTAL);
        header.setGravity(Gravity.CENTER_VERTICAL);

        TextView title = new TextView(this);
        title.setText("NETFLIX TV 伴侣");
        title.setTextColor(Color.parseColor("#E50914"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        header.addView(title, titleLp);

        tvVpnBadge = new TextView(this);
        tvVpnBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvVpnBadge.setTypeface(Typeface.DEFAULT_BOLD);
        tvVpnBadge.setPadding(dp(16), dp(8), dp(16), dp(8));
        header.addView(tvVpnBadge);
        root.addView(header);

        // 2. Status Dashboard Card
        LinearLayout dash = new LinearLayout(this);
        dash.setOrientation(LinearLayout.VERTICAL);
        dash.setPadding(dp(20), dp(14), dp(20), dp(14));
        GradientDrawable dashBg = new GradientDrawable();
        dashBg.setColor(Color.parseColor("#181B24"));
        dashBg.setCornerRadius(dp(12));
        dashBg.setStroke(dp(1), Color.parseColor("#2A2F3D"));
        dash.setBackground(dashBg);
        LinearLayout.LayoutParams dashLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dashLp.topMargin = dp(14);

        tvMetrics = new TextView(this);
        tvMetrics.setTextColor(Color.parseColor("#E8EAF0"));
        tvMetrics.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        dash.addView(tvMetrics);

        tvGuardStatus = new TextView(this);
        tvGuardStatus.setTextColor(Color.parseColor("#9BA3B5"));
        tvGuardStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams guardLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        guardLp.topMargin = dp(6);
        dash.addView(tvGuardStatus, guardLp);
        root.addView(dash, dashLp);

        // 3. Primary Big TV Action Row
        LinearLayout primaryRow = new LinearLayout(this);
        primaryRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(20);

        btnOpenNetflix = createTvButton("▶  立即打开 Netflix", "#E50914", true);
        btnOpenNetflix.setOnClickListener(v -> launchNetflixHome());
        primaryRow.addView(btnOpenNetflix, rowWeightParams(0));

        Button btnSearch = createTvButton("🔍  遥控器搜片", "#232836", true);
        btnSearch.setOnClickListener(v -> showTvSearchDialog());
        primaryRow.addView(btnSearch, rowWeightParams(dp(14)));

        Button btnNodes = createTvButton("🌐  切换节点 / 测速", "#232836", true);
        btnNodes.setOnClickListener(v -> showNodePickerDialog());
        primaryRow.addView(btnNodes, rowWeightParams(dp(14)));

        Button btnInputId = createTvButton("🔢  输入影片 ID 直播", "#232836", true);
        btnInputId.setOnClickListener(v -> showIdDirectPlayDialog());
        primaryRow.addView(btnInputId, rowWeightParams(dp(14)));

        root.addView(primaryRow, rowLp);

        // 4. Featured Quick-Play DeepLink Strip
        TextView secTitle = new TextView(this);
        secTitle.setText("🎬 一键直达热门剧集（跳过触屏首页，直接打开剧集详情页）");
        secTitle.setTextColor(Color.parseColor("#B8C0D0"));
        secTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        secTitle.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams secLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        secLp.topMargin = dp(22);
        root.addView(secTitle, secLp);

        HorizontalScrollView hScroll = new HorizontalScrollView(this);
        hScroll.setHorizontalScrollBarEnabled(false);
        LinearLayout showStrip = new LinearLayout(this);
        showStrip.setOrientation(LinearLayout.HORIZONTAL);
        showStrip.setPadding(dp(2), dp(10), dp(2), dp(10));

        for (int i = 0; i < FEATURED_SHOWS.length; i++) {
            final String showName = FEATURED_SHOWS[i][0];
            final String showId = FEATURED_SHOWS[i][1];
            Button card = createTvButton(showName + "\nID: " + showId, "#1D2230", false);
            card.setMinWidth(dp(200));
            card.setPadding(dp(18), dp(14), dp(18), dp(14));
            card.setOnClickListener(v -> launchNetflixDeepLink(showId, false));
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            if (i > 0) {
                clp.leftMargin = dp(12);
            }
            showStrip.addView(card, clp);
        }
        hScroll.addView(showStrip);
        root.addView(hScroll);

        // 5. Secondary Settings & Guard Controls Row
        TextView setHeader = new TextView(this);
        setHeader.setText("⚙️ 通用配置（无需电脑可扫码导入节点；支持勾选多应用分流与自定义遥控器功能键）");
        setHeader.setTextColor(Color.parseColor("#8D95A6"));
        setHeader.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        shLp.topMargin = dp(16);
        root.addView(setHeader, shLp);

        LinearLayout settingsRow = new LinearLayout(this);
        settingsRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams srLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        srLp.topMargin = dp(10);

        Button btnQrImport = createTvButton("📱 手机扫码传节点", "#1F3A5F", false);
        btnQrImport.setOnClickListener(v -> showLanQrImportDialog());
        settingsRow.addView(btnQrImport, rowWeightParams(0));

        btnAllowedApps = createTvButton("📺 分应用代理白名单", "#1A1E29", false);
        btnAllowedApps.setOnClickListener(v -> showAllowedAppsDialog());
        settingsRow.addView(btnAllowedApps, rowWeightParams(dp(10)));

        btnRemoteKeys = createTvButton("🎮 自定义遥控快捷键", "#1A1E29", false);
        btnRemoteKeys.setOnClickListener(v -> showRemoteKeyConfigDialog());
        settingsRow.addView(btnRemoteKeys, rowWeightParams(dp(10)));

        Button btnRestartVpn = createTvButton("🔄 重载 VPN 隧道", "#1A1E29", false);
        btnRestartVpn.setOnClickListener(v -> {
            VpnConfigManager.importFromTempIfPresent(this);
            ensureVpnRunning(true);
            Toast.makeText(this, "正在重新加载极简分应用隧道...", Toast.LENGTH_SHORT).show();
        });
        settingsRow.addView(btnRestartVpn, rowWeightParams(dp(10)));

        Button btnAccSetting = createTvButton("🛠️ 无障碍权限", "#1A1E29", false);
        btnAccSetting.setOnClickListener(v -> openAccessibilitySettings());
        settingsRow.addView(btnAccSetting, rowWeightParams(dp(10)));

        root.addView(settingsRow, srLp);
        scroll.addView(root);

        btnOpenNetflix.requestFocus();
        return scroll;
    }

    private LinearLayout.LayoutParams rowWeightParams(int leftMargin) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = leftMargin;
        return lp;
    }

    private Button createTvButton(String text, String bgColorHex, boolean large) {
        Button b = new Button(this);
        b.setAllCaps(false);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, large ? 17 : 14);
        b.setTypeface(Typeface.DEFAULT_BOLD);
        b.setFocusable(true);
        b.setFocusableInTouchMode(true);
        int padV = large ? dp(18) : dp(12);
        b.setPadding(dp(16), padV, dp(16), padV);

        final int baseColor = Color.parseColor(bgColorHex);
        applyButtonDrawable(b, baseColor, false);

        b.setOnFocusChangeListener((v, hasFocus) -> {
            applyButtonDrawable(b, baseColor, hasFocus);
            v.animate()
                    .scaleX(hasFocus ? 1.04f : 1.0f)
                    .scaleY(hasFocus ? 1.04f : 1.0f)
                    .setDuration(110L)
                    .start();
        });
        return b;
    }

    private void applyButtonDrawable(View v, int fillColor, boolean focused) {
        GradientDrawable gd = new GradientDrawable();
        gd.setColor(focused ? brighten(fillColor) : fillColor);
        gd.setCornerRadius(dp(10));
        if (focused) {
            gd.setStroke(dp(3), Color.WHITE);
        } else {
            gd.setStroke(dp(1), Color.parseColor("#303646"));
        }
        v.setBackground(gd);
    }

    private static int brighten(int color) {
        int r = Math.min(255, Color.red(color) + 26);
        int g = Math.min(255, Color.green(color) + 26);
        int b = Math.min(255, Color.blue(color) + 26);
        return Color.rgb(r, g, b);
    }

    private void refreshStatusUi() {
        Properties st = VpnConfigManager.loadProps(VpnConfigManager.getStatusFile(this));
        boolean running = isVpnStatusFreshAndRunning(st);
        String msg = st.getProperty("message", VpnConfigManager.hasMihomoConfig(this) ? "待启动" : "未导入配置");
        String activeNode = st.getProperty("active_node", "");

        long rssKb = parseLong(st.getProperty("total_rss_kb", "0"));
        long rxBytes = parseLong(st.getProperty("rx_bytes", "0"));
        long txBytes = parseLong(st.getProperty("tx_bytes", "0"));

        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setCornerRadius(dp(20));
        if (running) {
            tvVpnBadge.setText("🟢 专属隧道运行中");
            tvVpnBadge.setTextColor(Color.parseColor("#86EFAC"));
            badgeBg.setColor(Color.parseColor("#133322"));
            badgeBg.setStroke(dp(1), Color.parseColor("#22C55E"));
        } else {
            tvVpnBadge.setText("⚪ 隧道: " + msg);
            tvVpnBadge.setTextColor(Color.parseColor("#FCA5A5"));
            badgeBg.setColor(Color.parseColor("#36181B"));
            badgeBg.setStroke(dp(1), Color.parseColor("#EF4444"));
        }
        tvVpnBadge.setBackground(badgeBg);

        String rssStr = rssKb > 0 ? String.format(Locale.US, "%.1f MB", rssKb / 1024.0) : "--";
        String nodeDisplay = activeNode.isEmpty() ? "⚡ 自动优选" : activeNode;
        Properties prefs = VpnConfigManager.loadProps(VpnConfigManager.getPrefsFile(this));
        Set<String> allowedApps = VpnConfigManager.extractAllowedApps(this, prefs);
        String rawAllowedSig = VpnConfigManager.formatAllowedAppsSignature(allowedApps);
        if (!rawAllowedSig.equals(cachedDesiredAllowedSig)) {
            Set<String> installedSet = filterInstalledApps(allowedApps);
            cachedInstalledAllowedCount = installedSet.size();
            cachedInstalledAllowedSig = VpnConfigManager.formatAllowedAppsSignature(installedSet);
            cachedDesiredAllowedSig = rawAllowedSig;
        }
        int installedAllowedCount = cachedInstalledAllowedCount;
        int appliedAllowedCount = (int) parseLong(st.getProperty("applied_allowed_count", "0"));
        String appliedAllowedSig = st.getProperty("applied_allowed_sig", "");

        String whitelistStatus;
        if (running && appliedAllowedCount > 0 && cachedInstalledAllowedSig.equals(appliedAllowedSig)) {
            whitelistStatus = "已生效 " + appliedAllowedCount + " 个应用（其余直连）";
        } else if (running) {
            whitelistStatus = "已选 " + installedAllowedCount + " 个（当前生效 " + appliedAllowedCount + " 个，重载后同步）";
        } else {
            whitelistStatus = "已选 " + installedAllowedCount + " 个（隧道未运行）";
        }

        long rollbackTs = parseLong(st.getProperty("rollback_ts", "0"));
        if (rollbackTs > lastShownRollbackTs && System.currentTimeMillis() - rollbackTs < 60_000L) {
            lastShownRollbackTs = rollbackTs;
            String rollbackMsg = st.getProperty("rollback_notice", "").trim();
            if (!rollbackMsg.isEmpty()) {
                Toast.makeText(this, "⚠️ " + rollbackMsg, Toast.LENGTH_LONG).show();
            }
        }
        String actionKeyLabel = VpnConfigManager.formatKeyCodeLabel(VpnConfigManager.extractRemoteActionKey(prefs));

        tvMetrics.setText("当前节点: " + nodeDisplay
                + "    |    VPN 内存占用: " + rssStr
                + "    |    累计流量: ↓ " + formatBytes(rxBytes) + "  ↑ " + formatBytes(txBytes)
                + "\n分流白名单: " + whitelistStatus + "    |    遥控功能键: " + actionKeyLabel);

        boolean accEnabled = isAccessibilityServiceEnabled();
        boolean accAlive = !running || "true".equals(st.getProperty("acc_alive", "false"));
        String alwaysOnApp = Settings.Secure.getString(getContentResolver(), "always_on_vpn_app");
        boolean alwaysOn = getPackageName().equals(alwaysOnApp);

        String accStatusText;
        if (!accEnabled) {
            accStatusText = "⚠️ 遥控器无障碍外骨骼: 未开启（请点下方无障碍权限）";
        } else if (running && !accAlive) {
            accStatusText = "⚠️ 遥控器无障碍外骨骼: 已掉线(DEAD态)，正在自愈或点下方重连";
        } else {
            accStatusText = "🎮 遥控器无障碍外骨骼: 已激活";
        }

        tvGuardStatus.setText(
                (alwaysOn ? "🛡️ 系统 Always-On 免死监护: 已激活" : "⚠️ 系统 Always-On 免死监护: 待开启或通过 ADB 激活")
                        + "    |    "
                        + accStatusText
        );

        btnAllowedApps.setText("📺 分应用白名单 (" + installedAllowedCount + ")");
        btnRemoteKeys.setText("🎮 遥控键: " + actionKeyLabel.split(" ")[0]);
    }

    private void ensureVpnRunning(boolean forceReload) {
        if (!VpnConfigManager.hasMihomoConfig(this)) {
            Toast.makeText(this, "尚未发现节点配置，请先从电脑推送 Clash 节点", Toast.LENGTH_LONG).show();
            return;
        }
        Intent prep = VpnService.prepare(this);
        if (prep != null) {
            startActivityForResult(prep, REQ_VPN_PERMISSION);
            return;
        }
        startVpnServiceInternal(forceReload);
    }

    private void startVpnServiceInternal(boolean forceReload) {
        Intent svc = new Intent(this, Z7xVpnService.class);
        svc.setAction(forceReload ? Z7xVpnService.ACTION_RELOAD : Z7xVpnService.ACTION_START);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(svc);
        } else {
            startService(svc);
        }
        handler.postDelayed(this::refreshStatusUi, 900L);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_VPN_PERMISSION) {
            if (resultCode == RESULT_OK) {
                startVpnServiceInternal(false);
                if (pendingLaunchNetflixAfterVpn) {
                    pendingLaunchNetflixAfterVpn = false;
                    handler.postDelayed(this::launchNetflixHome, 700L);
                }
            } else {
                pendingLaunchNetflixAfterVpn = false;
                Toast.makeText(this, "必须允许 VPN 连接才能代理 Netflix", Toast.LENGTH_LONG).show();
            }
        }
    }

    private void launchNetflixHome() {
        if (VpnService.prepare(this) != null) {
            pendingLaunchNetflixAfterVpn = true;
            ensureVpnRunning(false);
            return;
        }
        ensureVpnRunning(false);
        Intent launch = getPackageManager().getLaunchIntentForPackage(VpnConfigManager.NETFLIX_PKG);
        if (launch == null) {
            launch = getPackageManager().getLaunchIntentForPackage(VpnConfigManager.NETFLIX_TV_PKG);
        }
        if (launch != null) {
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(launch);
            finishAndReleaseUiProcess();
        } else {
            Toast.makeText(this, "未找到已安装的 Netflix 客户端", Toast.LENGTH_LONG).show();
        }
    }

    private void launchNetflixDeepLink(String netflixId, boolean directWatch) {
        if (netflixId == null || netflixId.trim().isEmpty()) {
            return;
        }
        ensureVpnRunning(false);
        String cleanId = netflixId.trim().replaceAll("[^0-9]", "");
        if (cleanId.isEmpty()) {
            Toast.makeText(this, "请输入有效的数字影片 ID", Toast.LENGTH_SHORT).show();
            return;
        }
        String path = directWatch ? "watch/" : "title/";
        try {
            Intent intent = new Intent(Intent.ACTION_VIEW,
                    Uri.parse("https://www.netflix.com/" + path + cleanId));
            intent.addCategory(Intent.CATEGORY_BROWSABLE);
            intent.setPackage(VpnConfigManager.NETFLIX_PKG);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(intent);
            finishAndReleaseUiProcess();
        } catch (Exception e) {
            Toast.makeText(this, "调起 Netflix DeepLink 失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    private void executeRemoteSearch(String query) {
        String q = query == null ? "" : query.trim();
        if (q.isEmpty()) {
            Toast.makeText(this, "请先输入或选择搜索词", Toast.LENGTH_SHORT).show();
            return;
        }
        ensureVpnRunning(false);
        // Save query so NetflixRemoteService also injects via ACTION_SET_TEXT automatically!
        VpnConfigManager.setPendingSearchQuery(this, q);
        try {
            Intent searchIntent = new Intent(Intent.ACTION_SEARCH);
            searchIntent.setPackage(VpnConfigManager.NETFLIX_PKG);
            searchIntent.putExtra(SearchManager.QUERY, q);
            searchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            startActivity(searchIntent);
            finishAndReleaseUiProcess();
        } catch (Exception e) {
            // Fallback: launch Netflix normally; AccessibilityService will auto-click Search & fill text
            launchNetflixHome();
        }
    }

    private void showTvSearchDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(18), dp(24), dp(18));
        box.setBackgroundColor(Color.parseColor("#161922"));

        TextView header = new TextView(this);
        header.setText("🔍 遥控器搜片（方向键选字母/热词，直达 Netflix 搜索结果）");
        header.setTextColor(Color.WHITE);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(header);

        final StringBuilder inputBuf = new StringBuilder();
        final TextView inputDisplay = new TextView(this);
        inputDisplay.setText("输入关键词...");
        inputDisplay.setTextColor(Color.parseColor("#FACC15"));
        inputDisplay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        inputDisplay.setTypeface(Typeface.DEFAULT_BOLD);
        inputDisplay.setPadding(dp(16), dp(10), dp(16), dp(10));
        GradientDrawable inBg = new GradientDrawable();
        inBg.setColor(Color.parseColor("#0D0F14"));
        inBg.setCornerRadius(dp(8));
        inBg.setStroke(dp(1), Color.parseColor("#3B4254"));
        inputDisplay.setBackground(inBg);
        LinearLayout.LayoutParams inLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        inLp.topMargin = dp(12);
        box.addView(inputDisplay, inLp);

        final AlertDialog dialog = builder.setView(box).create();

        // Action row
        LinearLayout actionRow = new LinearLayout(this);
        actionRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams arLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        arLp.topMargin = dp(10);

        Button btnGo = createTvButton("✅ 立即在 Netflix 搜索", "#E50914", false);
        btnGo.setOnClickListener(v -> {
            dialog.dismiss();
            executeRemoteSearch(inputBuf.toString());
        });
        actionRow.addView(btnGo, rowWeightParams(0));

        Button btnSpace = createTvButton("空格", "#252B3B", false);
        btnSpace.setOnClickListener(v -> {
            inputBuf.append(' ');
            inputDisplay.setText(inputBuf.toString());
        });
        actionRow.addView(btnSpace, rowWeightParams(dp(8)));

        Button btnDel = createTvButton("⌫ 退格", "#252B3B", false);
        btnDel.setOnClickListener(v -> {
            if (inputBuf.length() > 0) {
                inputBuf.deleteCharAt(inputBuf.length() - 1);
            }
            inputDisplay.setText(inputBuf.length() == 0 ? "输入关键词..." : inputBuf.toString());
        });
        actionRow.addView(btnDel, rowWeightParams(dp(8)));

        Button btnClear = createTvButton("清空", "#252B3B", false);
        btnClear.setOnClickListener(v -> {
            inputBuf.setLength(0);
            inputDisplay.setText("输入关键词...");
        });
        actionRow.addView(btnClear, rowWeightParams(dp(8)));

        box.addView(actionRow, arLp);

        // On-screen TV Keyboard Grid (A-Z, 0-9)
        String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
        GridLayout keyGrid = new GridLayout(this);
        keyGrid.setColumnCount(12);
        LinearLayout.LayoutParams kgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        kgLp.topMargin = dp(12);

        for (int i = 0; i < chars.length(); i++) {
            final char ch = chars.charAt(i);
            Button kb = createTvButton(String.valueOf(ch), "#202534", false);
            kb.setPadding(dp(4), dp(8), dp(4), dp(8));
            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = 0;
            glp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            glp.setMargins(dp(3), dp(3), dp(3), dp(3));
            kb.setOnClickListener(v -> {
                inputBuf.append(Character.toLowerCase(ch));
                inputDisplay.setText(inputBuf.toString());
            });
            keyGrid.addView(kb, glp);
        }
        box.addView(keyGrid, kgLp);

        // One-click Chinese & category tags
        TextView tagTitle = new TextView(this);
        tagTitle.setText("🔥 一键中文热搜词 / 分类（点击直接搜索）：");
        tagTitle.setTextColor(Color.parseColor("#9BA3B5"));
        tagTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams ttLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ttLp.topMargin = dp(12);
        box.addView(tagTitle, ttLp);

        GridLayout tagGrid = new GridLayout(this);
        tagGrid.setColumnCount(6);
        LinearLayout.LayoutParams tgLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        tgLp.topMargin = dp(6);

        for (final String tag : QUICK_SEARCH_TAGS) {
            Button tb = createTvButton(tag, "#1D2433", false);
            tb.setPadding(dp(6), dp(8), dp(6), dp(8));
            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = 0;
            glp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            glp.setMargins(dp(4), dp(4), dp(4), dp(4));
            tb.setOnClickListener(v -> {
                dialog.dismiss();
                executeRemoteSearch(tag);
            });
            tagGrid.addView(tb, glp);
        }
        box.addView(tagGrid, tgLp);

        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.88f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void showIdDirectPlayDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(20), dp(24), dp(20));
        box.setBackgroundColor(Color.parseColor("#161922"));

        TextView title = new TextView(this);
        title.setText("🔢 输入 Netflix 8 位数字影片 ID（如网址 /title/80057281 中的数字）");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);

        final StringBuilder idBuf = new StringBuilder();
        final TextView disp = new TextView(this);
        disp.setText("请输入数字 ID...");
        disp.setTextColor(Color.parseColor("#FACC15"));
        disp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        disp.setTypeface(Typeface.DEFAULT_BOLD);
        disp.setPadding(dp(16), dp(12), dp(16), dp(12));
        box.addView(disp);

        final AlertDialog dialog = builder.setView(box).create();

        GridLayout numGrid = new GridLayout(this);
        numGrid.setColumnCount(5);
        for (int i = 0; i <= 9; i++) {
            final char digit = (char) ('0' + i);
            Button nb = createTvButton(String.valueOf(digit), "#222838", false);
            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = 0;
            glp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            glp.setMargins(dp(4), dp(4), dp(4), dp(4));
            nb.setOnClickListener(v -> {
                idBuf.append(digit);
                disp.setText(idBuf.toString());
            });
            numGrid.addView(nb, glp);
        }
        box.addView(numGrid);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams alp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        alp.topMargin = dp(12);

        Button btnWatch = createTvButton("▶ 直接全屏播放 (watch)", "#E50914", false);
        btnWatch.setOnClickListener(v -> {
            dialog.dismiss();
            launchNetflixDeepLink(idBuf.toString(), true);
        });
        actions.addView(btnWatch, rowWeightParams(0));

        Button btnDetail = createTvButton("📄 打开剧集选集页 (title)", "#252C3D", false);
        btnDetail.setOnClickListener(v -> {
            dialog.dismiss();
            launchNetflixDeepLink(idBuf.toString(), false);
        });
        actions.addView(btnDetail, rowWeightParams(dp(10)));

        Button btnBack = createTvButton("⌫ 退格", "#252C3D", false);
        btnBack.setOnClickListener(v -> {
            if (idBuf.length() > 0) {
                idBuf.deleteCharAt(idBuf.length() - 1);
            }
            disp.setText(idBuf.length() == 0 ? "请输入数字 ID..." : idBuf.toString());
        });
        actions.addView(btnBack, rowWeightParams(dp(10)));

        box.addView(actions, alp);
        dialog.show();
    }

    private void showNodePickerDialog() {
        Toast.makeText(this, "正在读取节点与延迟...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                if (!MihomoApiClient.isControllerAlive(MainActivity.this)) {
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        Toast.makeText(this, "请先启动 VPN 隧道后再切换节点", Toast.LENGTH_SHORT).show();
                    });
                    return;
                }
                final MihomoApiClient.ProxyGroupInfo info = MihomoApiClient.fetchProxyGroup(MainActivity.this);
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    renderNodeDialog(info);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    Toast.makeText(this, "读取节点失败: " + e.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }).start();
    }

    private void renderNodeDialog(MihomoApiClient.ProxyGroupInfo info) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.parseColor("#161922"));

        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(dp(24), dp(20), dp(24), dp(20));

        TextView header = new TextView(this);
        header.setText("🌐 选择 Netflix 出口节点（当前: " + info.current + "）");
        header.setTextColor(Color.WHITE);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        list.addView(header);

        final AlertDialog dialog = builder.setView(sv).create();

        Button btnSpeedTest = createTvButton("⚡ 一键并发测速全部节点", "#1F3A5F", false);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(12);
        stLp.bottomMargin = dp(8);
        btnSpeedTest.setOnClickListener(v -> {
            btnSpeedTest.setText("⏳ 测速中，请稍候 3 秒...");
            new Thread(() -> {
                MihomoApiClient.triggerGroupDelayTest(MainActivity.this);
                try {
                    final MihomoApiClient.ProxyGroupInfo refreshed = MihomoApiClient.fetchProxyGroup(MainActivity.this);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        dialog.dismiss();
                        renderNodeDialog(refreshed);
                    });
                } catch (Exception ignored) {
                }
            }).start();
        });
        list.addView(btnSpeedTest, stLp);

        for (final String nodeName : info.all) {
            boolean selected = nodeName.equals(info.current);
            Integer delay = info.delays.get(nodeName);
            String delayLabel = (delay != null && delay > 0) ? (delay + " ms") : "未测速";
            if ("⚡ 自动优选".equals(nodeName) && !info.autoResolvedNow.isEmpty()) {
                delayLabel = "当前命中: " + info.autoResolvedNow;
            }
            String label = (selected ? "✅ " : "   ") + nodeName + "    [" + delayLabel + "]";
            Button item = createTvButton(label, selected ? "#7F1D1D" : "#222736", false);
            item.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
            LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            ilp.topMargin = dp(6);
            item.setOnClickListener(v -> {
                new Thread(() -> {
                    boolean ok = MihomoApiClient.selectNode(MainActivity.this, nodeName);
                    VpnConfigManager.setSelectedNode(MainActivity.this, nodeName);
                    runOnUiThread(() -> {
                        if (isFinishing() || isDestroyed()) return;
                        dialog.dismiss();
                        refreshStatusUi();
                        Toast.makeText(MainActivity.this,
                                ok ? ("已切换节点: " + nodeName) : "切换失败", Toast.LENGTH_SHORT).show();
                    });
                }).start();
            });
            list.addView(item, ilp);
        }

        sv.addView(list);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.78f),
                    (int) (getResources().getDisplayMetrics().heightPixels * 0.82f));
        }
    }

    // =========================================================================
    // P2-A: Zero-ADB LAN Phone QR / Web Clash Config Importer Dialog
    // =========================================================================

    private void showLanQrImportDialog() {
        dismissQrDialogAndStopServer();

        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        LinearLayout container = new LinearLayout(this);
        container.setOrientation(LinearLayout.HORIZONTAL);
        container.setGravity(Gravity.CENTER_VERTICAL);
        container.setPadding(dp(28), dp(24), dp(28), dp(24));
        container.setBackgroundColor(Color.parseColor("#161922"));

        ImageView qrView = new ImageView(this);
        qrView.setBackgroundColor(Color.WHITE);
        qrView.setPadding(dp(8), dp(8), dp(8), dp(8));
        LinearLayout.LayoutParams qrLp = new LinearLayout.LayoutParams(dp(250), dp(250));
        container.addView(qrView, qrLp);

        LinearLayout infoCol = new LinearLayout(this);
        infoCol.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams infoLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        infoLp.leftMargin = dp(24);

        TextView title = new TextView(this);
        title.setText("📱 手机扫码导入 Clash 节点（无需电脑 ADB）");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        infoCol.addView(title);

        TextView guide = new TextView(this);
        guide.setText("1. 请在可信家庭 Wi-Fi 局域网内使用，确保手机与电视同网段\n"
                + "2. 用手机相机 / 微信扫描左侧二维码，或直接在手机浏览器输入下方地址\n"
                + "3. 粘贴 Clash/Mihomo 专用订阅链接或上传 .yaml 文件（自动预校验，失败保留原配置）\n"
                + "4. 一次性令牌在成功导入、关闭弹窗或切换后台后立即作废");
        guide.setTextColor(Color.parseColor("#B8C0D0"));
        guide.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams gLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gLp.topMargin = dp(10);
        infoCol.addView(guide, gLp);

        final TextView tvUrl = new TextView(this);
        tvUrl.setText("正在启动局域网临时服务...");
        tvUrl.setTextColor(Color.parseColor("#FACC15"));
        tvUrl.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvUrl.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        tvUrl.setPadding(dp(12), dp(10), dp(12), dp(10));
        GradientDrawable urlBg = new GradientDrawable();
        urlBg.setColor(Color.parseColor("#0D0F14"));
        urlBg.setCornerRadius(dp(8));
        urlBg.setStroke(dp(1), Color.parseColor("#3B4254"));
        tvUrl.setBackground(urlBg);
        LinearLayout.LayoutParams uLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        uLp.topMargin = dp(12);
        infoCol.addView(tvUrl, uLp);

        final TextView tvStatus = new TextView(this);
        tvStatus.setText("⏳ 等待手机推送配置...");
        tvStatus.setTextColor(Color.parseColor("#86EFAC"));
        tvStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(10);
        infoCol.addView(tvStatus, stLp);

        final AlertDialog dialog = builder.setView(container).create();
        activeQrDialog = dialog;
        dialog.setOnDismissListener(d -> {
            if (activeQrDialog == dialog) {
                activeQrDialog = null;
            }
            stopLanServer();
        });

        Button btnClose = createTvButton("关闭弹窗", "#252B3B", false);
        LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        cLp.topMargin = dp(14);
        btnClose.setOnClickListener(v -> dialog.dismiss());
        infoCol.addView(btnClose, cLp);

        container.addView(infoCol, infoLp);

        activeLanServer = new LanConfigServer(this, new LanConfigServer.ImportListener() {
            @Override
            public void onConfigImported(int nodeCount) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    tvStatus.setText("✅ 预校验通过！已导入 " + nodeCount + " 个节点，正在热重载隧道...");
                    Toast.makeText(MainActivity.this, "✅ 手机导入成功：" + nodeCount + " 个节点", Toast.LENGTH_LONG).show();
                    ensureVpnRunning(true);
                    refreshStatusUi();
                    handler.postDelayed(() -> {
                        if (!isFinishing() && !isDestroyed() && dialog.isShowing()) {
                            dialog.dismiss();
                        }
                    }, 900L);
                });
            }

            @Override
            public void onImportError(String errorMessage) {
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    tvStatus.setText("❌ 导入失败: " + errorMessage);
                });
            }
        });

        try {
            String url = activeLanServer.start();
            tvUrl.setText(url);
            Bitmap bmp = QrCodeGenerator.encodeToBitmap(url, 360);
            qrView.setImageBitmap(bmp);
        } catch (Exception e) {
            qrView.setVisibility(View.GONE);
            tvUrl.setText("局域网服务未启动");
            tvStatus.setText("❌ " + (e.getMessage() != null ? e.getMessage() : "请先连接 Wi-Fi 后重试"));
            stopLanServer();
        }

        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
            dialog.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.86f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    // =========================================================================
    // P2-B: Visual Per-App Proxy Whitelist Selector
    // =========================================================================

    private static final class AppItem {
        final String packageName;
        final String label;
        final boolean curated;
        boolean selected;

        AppItem(String packageName, String label, boolean curated, boolean selected) {
            this.packageName = packageName;
            this.label = label;
            this.curated = curated;
            this.selected = selected;
        }
    }

    private void showAllowedAppsDialog() {
        Toast.makeText(this, "正在扫描已安装应用...", Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            PackageManager pm = getPackageManager();
            String selfPkg = getPackageName();
            Set<String> currentAllowed = VpnConfigManager.getAllowedApps(MainActivity.this);
            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
            List<AppItem> items = new ArrayList<>();

            for (ApplicationInfo ai : installed) {
                if (ai.packageName == null || ai.packageName.equals(selfPkg)) {
                    continue;
                }
                boolean isCurated = VpnConfigManager.CURATED_STREAMING_PKGS.contains(ai.packageName);
                boolean isSystem = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0
                        && (ai.flags & ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0;
                boolean isSelected = currentAllowed.contains(ai.packageName);
                // Show curated streaming apps, already-selected apps, and user-installed apps
                if (!isCurated && !isSelected && isSystem) {
                    continue;
                }
                CharSequence labelCs = pm.getApplicationLabel(ai);
                String label = labelCs != null ? labelCs.toString().trim() : ai.packageName;
                if (label.isEmpty()) {
                    label = ai.packageName;
                }
                items.add(new AppItem(ai.packageName, label, isCurated, isSelected));
            }

            Collections.sort(items, (a, b) -> {
                if (a.selected != b.selected) return a.selected ? -1 : 1;
                if (a.curated != b.curated) return a.curated ? -1 : 1;
                return a.label.compareToIgnoreCase(b.label);
            });

            runOnUiThread(() -> {
                if (isFinishing() || isDestroyed()) return;
                renderAllowedAppsDialog(items);
            });
        }).start();
    }

    private void renderAllowedAppsDialog(final List<AppItem> items) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        LinearLayout wrapper = new LinearLayout(this);
        wrapper.setOrientation(LinearLayout.VERTICAL);
        wrapper.setPadding(dp(24), dp(18), dp(24), dp(18));
        wrapper.setBackgroundColor(Color.parseColor("#161922"));

        TextView header = new TextView(this);
        header.setText("📺 分应用代理白名单（仅勾选的应用走隧道，其余国内应用 100% 直连）");
        header.setTextColor(Color.WHITE);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        wrapper.addView(header);

        final AlertDialog dialog = builder.setView(wrapper).create();

        LinearLayout topActions = new LinearLayout(this);
        topActions.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams taLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        taLp.topMargin = dp(12);
        taLp.bottomMargin = dp(8);

        Button btnSave = createTvButton("💾 保存并热重载 VPN 隧道", "#E50914", false);
        btnSave.setOnClickListener(v -> {
            Set<String> chosen = new LinkedHashSet<>();
            for (AppItem it : items) {
                if (it.selected) {
                    chosen.add(it.packageName);
                }
            }
            if (chosen.isEmpty()) {
                Toast.makeText(this, "请至少保留一个需要加速的应用（如 Netflix）", Toast.LENGTH_SHORT).show();
                return;
            }
            VpnConfigManager.setAllowedApps(this, chosen);
            dialog.dismiss();
            if (VpnConfigManager.hasMihomoConfig(this)) {
                ensureVpnRunning(true);
                Toast.makeText(this, "已保存代理白名单（" + chosen.size() + " 个应用），正在应用到隧道...", Toast.LENGTH_SHORT).show();
            } else {
                Toast.makeText(this, "已保存代理白名单（" + chosen.size() + " 个应用），导入节点并启动后生效", Toast.LENGTH_LONG).show();
            }
            refreshStatusUi();
        });
        topActions.addView(btnSave, rowWeightParams(0));

        Button btnCancel = createTvButton("取消", "#252B3B", false);
        btnCancel.setOnClickListener(v -> dialog.dismiss());
        topActions.addView(btnCancel, rowWeightParams(dp(12)));
        wrapper.addView(topActions, taLp);

        // Use ListView with native view recycling so all installed user apps remain reachable with minimal RAM
        ListView listView = new ListView(this);
        listView.setDivider(null);
        listView.setDividerHeight(dp(6));
        listView.setItemsCanFocus(false);
        listView.setDrawSelectorOnTop(true);

        GradientDrawable selectorDrawable = new GradientDrawable();
        selectorDrawable.setCornerRadius(dp(10));
        selectorDrawable.setColor(Color.parseColor("#22FFD600"));
        selectorDrawable.setStroke(dp(3), Color.parseColor("#FFD600"));
        listView.setSelector(selectorDrawable);

        final BaseAdapter adapter = new BaseAdapter() {
            @Override
            public int getCount() {
                return items.size();
            }

            @Override
            public AppItem getItem(int position) {
                return items.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView row;
                if (convertView instanceof TextView) {
                    row = (TextView) convertView;
                } else {
                    row = new TextView(MainActivity.this);
                    row.setTextColor(Color.WHITE);
                    row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                    row.setTypeface(Typeface.DEFAULT_BOLD);
                    row.setPadding(dp(16), dp(12), dp(16), dp(12));
                    row.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
                }
                AppItem item = items.get(position);
                String tag = item.curated ? " [推荐流媒体]" : "";
                row.setText((item.selected ? "✅ " : "⬜ ") + item.label + tag + "    (" + item.packageName + ")");
                GradientDrawable bg = new GradientDrawable();
                bg.setCornerRadius(dp(10));
                bg.setColor(Color.parseColor(item.selected ? "#143D2B" : "#222736"));
                bg.setStroke(dp(1), Color.parseColor("#323B4D"));
                row.setBackground(bg);
                return row;
            }
        };
        listView.setAdapter(adapter);
        listView.setOnItemClickListener((parent, view, position, id) -> {
            AppItem item = items.get(position);
            item.selected = !item.selected;
            adapter.notifyDataSetChanged();
        });

        LinearLayout.LayoutParams lvLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        wrapper.addView(listView, lvLp);

        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.82f),
                    (int) (getResources().getDisplayMetrics().heightPixels * 0.84f));
        }
    }

    // =========================================================================
    // P3: Customizable TV Remote Keybindings Dialog + Interactive Key Capture
    // =========================================================================

    private void showRemoteKeyConfigDialog() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(Color.parseColor("#161922"));

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(20), dp(24), dp(20));

        TextView header = new TextView(this);
        header.setText("🎮 自定义遥控器快捷键（适配小米/当贝/TCL 等劫持菜单键的机型）");
        header.setTextColor(Color.WHITE);
        header.setTextSize(TypedValue.COMPLEX_UNIT_SP, 18);
        header.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(header);

        TextView desc = new TextView(this);
        desc.setText("• 「功能键」：播放时短按换字幕、选片时短按切自由飞鼠、长按呼出搜片（默认 MENU 菜单键）\n"
                + "• 「独立搜片键」（可选）：绑定后按 1 下直接呼出搜片键盘\n"
                + "• 为防误操作锁死遥控器，方向键、OK、返回、主页、音量键和电源键受系统保护不可改绑");
        desc.setTextColor(Color.parseColor("#9BA3B5"));
        desc.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams dLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dLp.topMargin = dp(8);
        box.addView(desc, dLp);

        final TextView tvCurrent = new TextView(this);
        tvCurrent.setTextColor(Color.parseColor("#FACC15"));
        tvCurrent.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        tvCurrent.setTypeface(Typeface.DEFAULT_BOLD);
        LinearLayout.LayoutParams curLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        curLp.topMargin = dp(12);
        curLp.bottomMargin = dp(10);
        box.addView(tvCurrent, curLp);

        final Runnable updateCurrentLabel = () -> {
            String actLbl = VpnConfigManager.formatKeyCodeLabel(VpnConfigManager.getRemoteActionKey(this));
            String schLbl = VpnConfigManager.formatKeyCodeLabel(VpnConfigManager.getRemoteSearchKey(this));
            tvCurrent.setText("当前功能键: " + actLbl + "    |    独立搜片键: " + schLbl);
            refreshStatusUi();
        };
        updateCurrentLabel.run();

        final AlertDialog dialog = builder.setView(sv).create();

        // Live hardware key capture row
        LinearLayout captureRow = new LinearLayout(this);
        captureRow.setOrientation(LinearLayout.HORIZONTAL);

        Button btnCaptureAction = createTvButton("🎤 按键录入：修改「功能键」", "#E50914", false);
        btnCaptureAction.setOnClickListener(v -> showKeyCaptureModal(true, updateCurrentLabel));
        captureRow.addView(btnCaptureAction, rowWeightParams(0));

        Button btnCaptureSearch = createTvButton("🎤 按键录入：修改「独立搜片键」", "#1F3A5F", false);
        btnCaptureSearch.setOnClickListener(v -> showKeyCaptureModal(false, updateCurrentLabel));
        captureRow.addView(btnCaptureSearch, rowWeightParams(dp(10)));

        Button btnReset = createTvButton("↺ 恢复默认（菜单键）", "#252B3B", false);
        btnReset.setOnClickListener(v -> {
            VpnConfigManager.resetRemoteKeys(this);
            updateCurrentLabel.run();
            Toast.makeText(this, "已恢复默认按键映射（菜单键 MENU）", Toast.LENGTH_SHORT).show();
        });
        captureRow.addView(btnReset, rowWeightParams(dp(10)));

        box.addView(captureRow);

        // Safe preset grid for quick 1-click selection of Action Key
        TextView presetTitle = new TextView(this);
        presetTitle.setText("⚡ 常用电视遥控器功能键预设（点击直接切换「功能键」）：");
        presetTitle.setTextColor(Color.parseColor("#B8C0D0"));
        presetTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        LinearLayout.LayoutParams ptLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ptLp.topMargin = dp(14);
        ptLp.bottomMargin = dp(6);
        box.addView(presetTitle, ptLp);

        int[] presets = new int[]{
                KeyEvent.KEYCODE_MENU,
                KeyEvent.KEYCODE_INFO,
                KeyEvent.KEYCODE_GUIDE,
                KeyEvent.KEYCODE_CAPTIONS,
                KeyEvent.KEYCODE_PROG_RED,
                KeyEvent.KEYCODE_BOOKMARK
        };
        GridLayout presetGrid = new GridLayout(this);
        presetGrid.setColumnCount(3);
        for (final int code : presets) {
            Button pb = createTvButton(VpnConfigManager.formatKeyCodeLabel(code), "#222736", false);
            GridLayout.LayoutParams glp = new GridLayout.LayoutParams();
            glp.width = 0;
            glp.columnSpec = GridLayout.spec(GridLayout.UNDEFINED, 1f);
            glp.setMargins(dp(4), dp(4), dp(4), dp(4));
            pb.setOnClickListener(v -> {
                VpnConfigManager.setRemoteActionKey(this, code);
                updateCurrentLabel.run();
                Toast.makeText(this, "✅ 功能键已切换为 " + VpnConfigManager.formatKeyCodeLabel(code), Toast.LENGTH_SHORT).show();
            });
            presetGrid.addView(pb, glp);
        }
        box.addView(presetGrid);

        LinearLayout bottomRow = new LinearLayout(this);
        bottomRow.setOrientation(LinearLayout.HORIZONTAL);
        LinearLayout.LayoutParams brLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        brLp.topMargin = dp(14);

        Button btnClearSearch = createTvButton("清除独立搜片键", "#252B3B", false);
        btnClearSearch.setOnClickListener(v -> {
            VpnConfigManager.setRemoteSearchKey(this, 0);
            updateCurrentLabel.run();
            Toast.makeText(this, "已清除独立搜片键（恢复长按功能键搜片）", Toast.LENGTH_SHORT).show();
        });
        bottomRow.addView(btnClearSearch, rowWeightParams(0));

        Button btnDone = createTvButton("完成", "#252B3B", false);
        btnDone.setOnClickListener(v -> dialog.dismiss());
        bottomRow.addView(btnDone, rowWeightParams(dp(12)));
        box.addView(bottomRow, brLp);

        sv.addView(box);
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setLayout((int) (getResources().getDisplayMetrics().widthPixels * 0.84f),
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }
    }

    private void showKeyCaptureModal(final boolean forActionKey, final Runnable onUpdated) {
        AlertDialog.Builder builder = new AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(28), dp(24), dp(28), dp(24));
        box.setBackgroundColor(Color.parseColor("#1B2030"));

        TextView title = new TextView(this);
        title.setText(forActionKey ? "🎤 请直接按一下遥控器上想绑定的「功能键」..." : "🎤 请直接按一下遥控器上想绑定的「独立搜片键」...");
        title.setTextColor(Color.parseColor("#FFD600"));
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 19);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        box.addView(title);

        TextView hint = new TextView(this);
        hint.setText("按【返回键】取消录入（方向键、OK、主页、音量与电源键不可绑定）");
        hint.setTextColor(Color.parseColor("#B8C0D0"));
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        LinearLayout.LayoutParams hLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hLp.topMargin = dp(12);
        box.addView(hint, hLp);

        final AlertDialog captureDialog = builder.setView(box).create();
        captureDialog.setOnKeyListener((d, keyCode, event) -> {
            if (event.getAction() != KeyEvent.ACTION_DOWN) {
                return false;
            }
            if (keyCode == KeyEvent.KEYCODE_BACK) {
                captureDialog.dismiss();
                return true;
            }
            if (VpnConfigManager.isProtectedKeyCode(keyCode)) {
                Toast.makeText(MainActivity.this,
                        "⚠️ " + VpnConfigManager.formatKeyCodeLabel(keyCode) + " 为系统核心键，请改按其他闲置键",
                        Toast.LENGTH_SHORT).show();
                return true;
            }
            boolean ok = forActionKey
                    ? VpnConfigManager.setRemoteActionKey(MainActivity.this, keyCode)
                    : VpnConfigManager.setRemoteSearchKey(MainActivity.this, keyCode);
            if (ok) {
                Toast.makeText(MainActivity.this,
                        "✅ 已绑定为：" + VpnConfigManager.formatKeyCodeLabel(keyCode),
                        Toast.LENGTH_SHORT).show();
                if (onUpdated != null) {
                    onUpdated.run();
                }
                captureDialog.dismiss();
            } else {
                Toast.makeText(MainActivity.this,
                        "⚠️ 该按键与当前「功能键」冲突，请改按其他闲置键",
                        Toast.LENGTH_SHORT).show();
            }
            return true;
        });
        captureDialog.show();
    }

    private Set<String> filterInstalledApps(Set<String> pkgs) {
        Set<String> installed = new LinkedHashSet<>();
        if (pkgs == null || pkgs.isEmpty()) {
            return installed;
        }
        PackageManager pm = getPackageManager();
        for (String pkg : pkgs) {
            try {
                pm.getPackageInfo(pkg, 0);
                installed.add(pkg);
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        return installed;
    }

    private boolean isAccessibilityServiceEnabled() {
        String expected = getPackageName() + "/" + NetflixRemoteService.class.getName();
        String shortExpected = getPackageName() + "/." + NetflixRemoteService.class.getSimpleName();
        String enabledServices = Settings.Secure.getString(
                getContentResolver(), Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (TextUtils.isEmpty(enabledServices)) {
            return false;
        }
        for (String s : enabledServices.split(":")) {
            if (expected.equalsIgnoreCase(s) || shortExpected.equalsIgnoreCase(s)) {
                return true;
            }
        }
        return false;
    }

    private void openAccessibilitySettings() {
        if (isAccessibilityServiceEnabled()
                && checkSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED) {
            Intent svc = new Intent(this, Z7xVpnService.class);
            svc.setAction(Z7xVpnService.ACTION_HEAL_ACC);
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svc);
                } else {
                    startService(svc);
                }
                Toast.makeText(this, "🔄 正在自动重连遥控器无障碍外骨骼...", Toast.LENGTH_SHORT).show();
                handler.postDelayed(this::refreshStatusUi, 1600L);
                return;
            } catch (Throwable ignored) {
            }
        }
        try {
            startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS));
        } catch (Exception e) {
            Toast.makeText(this, "已通过 ADB 自动开启无障碍服务", Toast.LENGTH_SHORT).show();
        }
    }

    private int dp(int value) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, value, getResources().getDisplayMetrics()));
    }

    private static long parseLong(String s) {
        try {
            return Long.parseLong(s);
        } catch (Exception e) {
            return 0L;
        }
    }

    private static String formatBytes(long b) {
        if (b < 1024L) {
            return b + " B";
        }
        if (b < 1024L * 1024L) {
            return String.format(Locale.US, "%.1f KB", b / 1024.0);
        }
        if (b < 1024L * 1024L * 1024L) {
            return String.format(Locale.US, "%.1f MB", b / (1024.0 * 1024.0));
        }
        return String.format(Locale.US, "%.2f GB", b / (1024.0 * 1024.0 * 1024.0));
    }
}
