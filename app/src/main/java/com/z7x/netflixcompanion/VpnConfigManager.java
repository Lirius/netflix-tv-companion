package com.z7x.netflixcompanion;

import android.content.Context;
import android.os.Process;
import android.util.Log;
import android.view.KeyEvent;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.TimeUnit;

public final class VpnConfigManager {
    private static final String TAG = "Z7xVpnCfg";
    public static final int SOCKS_PORT = 18798;
    public static final int CONTROLLER_PORT = 18799;
    public static final String NETFLIX_PKG = "com.netflix.mediaclient";
    public static final String NETFLIX_TV_PKG = "com.netflix.ninja";
    public static final String YOUTUBE_PKG = "com.google.android.youtube";
    public static final String YOUTUBE_TV_PKG = "com.google.android.youtube.tv";
    public static final String ADB_IMPORT_TEMP_PATH = "/data/local/tmp/_z7x_import.yaml";

    public static final List<String> CURATED_STREAMING_PKGS = Collections.unmodifiableList(Arrays.asList(
            NETFLIX_PKG,
            NETFLIX_TV_PKG,
            YOUTUBE_PKG,
            YOUTUBE_TV_PKG,
            "io.gh.reisxd.tizentube.cobalt",
            "org.smarttube.stable",
            "com.teamsmart.videomanager.tv",
            "com.liskovsoft.smarttubetv.beta",
            "com.disney.disneyplus",
            "com.spotify.tv.android",
            "com.spotify.music",
            "com.wbd.stream",
            "com.hbo.hbonow",
            "com.amazon.amazonvideo.livingroom"
    ));

    private static final Object PREFS_LOCK = new Object();
    private static final Object CONFIG_LOCK = new Object();

    public interface PrefsMutator {
        void mutate(Properties props);
    }

    public interface ValidationCancel {
        boolean isCancelled();
        void registerProcess(java.lang.Process proc);
        void unregisterProcess(java.lang.Process proc);
    }

    private VpnConfigManager() {
    }

    public static File getVpnDir(Context context) {
        File dir = new File(context.getFilesDir(), "vpn");
        if (!dir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
        }
        return dir;
    }

    public static File getMihomoConfigFile(Context context) {
        return new File(getVpnDir(context), "mihomo.yaml");
    }

    public static File getMihomoBackupFile(Context context) {
        return new File(getVpnDir(context), "mihomo.yaml.bak");
    }

    public static File getMihomoPendingFile(Context context) {
        return new File(getVpnDir(context), "mihomo.pending");
    }

    public static File getMihomoMetaFile(Context context) {
        return new File(getVpnDir(context), "mihomo.meta");
    }

    public static File getHevConfigFile(Context context) {
        return new File(getVpnDir(context), "hev.yaml");
    }

    public static File getPrefsFile(Context context) {
        return new File(getVpnDir(context), "prefs.properties");
    }

    public static File getStatusFile(Context context) {
        return new File(getVpnDir(context), "status.properties");
    }

    private static File uniqueTempFile(File target) {
        String suffix = "." + Process.myPid() + "." + Thread.currentThread().getId() + ".tmp";
        return new File(target.getParentFile(), target.getName() + suffix);
    }

    public static boolean hasMihomoConfig(Context context) {
        File f = getMihomoConfigFile(context);
        return f.exists() && f.length() > 32;
    }

    /**
     * Cross-process transactional read-modify-write on prefs.properties guarded by PREFS_LOCK + FileLock,
     * with a monotonic prefs_ver counter so cross-process readers never miss sub-second updates.
     */
    public static void updatePrefs(Context context, PrefsMutator mutator) {
        synchronized (PREFS_LOCK) {
            File lockFile = new File(getVpnDir(context), ".prefs.lock");
            File prefsFile = getPrefsFile(context);
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                Properties props = loadProps(prefsFile);
                mutator.mutate(props);
                long ver = 0L;
                try {
                    ver = Long.parseLong(props.getProperty("prefs_ver", "0"));
                } catch (NumberFormatException ignoredEx) {
                }
                props.setProperty("prefs_ver", Long.toString(ver + 1L));
                saveProps(prefsFile, props);
                // Restrict prefs.properties (contains controller_secret) to owner only
                //noinspection ResultOfMethodCallIgnored
                prefsFile.setReadable(false, false);
                //noinspection ResultOfMethodCallIgnored
                prefsFile.setReadable(true, true);
            } catch (IOException e) {
                Log.e(TAG, "updatePrefs failed", e);
            }
        }
    }

    public static long getPrefsVersion(Context context) {
        Properties p = loadProps(getPrefsFile(context));
        try {
            return Long.parseLong(p.getProperty("prefs_ver", "0"));
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /**
     * Per-install random secret used to authenticate loopback Mihomo REST API requests (127.0.0.1:18799),
     * preventing other apps on the same TV from querying or hijacking proxy state.
     */
    public static String getOrCreateControllerSecret(Context context) {
        Properties p = loadProps(getPrefsFile(context));
        String existing = p.getProperty("controller_secret", "").trim();
        if (existing.length() >= 16) {
            return existing;
        }
        byte[] raw = new byte[12];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(24);
        for (byte b : raw) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        final String generated = sb.toString();
        final String[] holder = new String[]{generated};
        updatePrefs(context, props -> {
            String cur = props.getProperty("controller_secret", "").trim();
            if (cur.length() >= 16) {
                holder[0] = cur;
            } else {
                props.setProperty("controller_secret", generated);
                holder[0] = generated;
            }
        });
        return holder[0];
    }

    /**
     * Ensures the active mihomo.yaml includes the local controller secret (handles both LAN and ADB imports).
     * Serialized under CONFIG_LOCK + cross-process .import.lock.
     */
    public static void ensureControllerSecretInConfig(Context context) {
        String secret = getOrCreateControllerSecret(context);
        synchronized (CONFIG_LOCK) {
            File lockFile = new File(getVpnDir(context), ".import.lock");
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                File cfg = getMihomoConfigFile(context);
                if (!cfg.exists() || cfg.length() <= 32) {
                    return;
                }
                String text = readFileUtf8(cfg);
                String desiredLine = "secret: " + ClashYamlConverter.yamlDoubleQuote(secret);
                String updated;
                if (text.contains("\nsecret:") || text.startsWith("secret:")) {
                    updated = text.replaceFirst("(?m)^secret\\s*:.*$", desiredLine);
                } else if (text.contains("external-controller:")) {
                    updated = text.replaceFirst("(?m)^(external-controller\\s*:.*)$", "$1\n" + desiredLine);
                } else {
                    updated = desiredLine + "\n" + text;
                }
                if (!updated.equals(text)) {
                    writeTextAtomic(cfg, updated);
                    //noinspection ResultOfMethodCallIgnored
                    cfg.setReadable(false, false);
                    //noinspection ResultOfMethodCallIgnored
                    cfg.setReadable(true, true);
                }
            } catch (IOException e) {
                Log.w(TAG, "ensureControllerSecretInConfig warning", e);
            }
        }
    }

    /**
     * Stage 1 (lock-free, cancellable): writes candidate YAML and validates it with
     * `libmihomo.so -t -d <isolated_tmp_dir> -f <candidate>` WITHOUT holding CONFIG_LOCK,
     * PREFS_LOCK, or .import.lock, so UI status reads and dialog cancel/stop never block.
     * Caller MUST delete the returned candidate file in a finally block if not committed.
     */
    public static File validateMihomoCandidate(Context context, String minimalYaml, ValidationCancel cancel) throws IOException {
        if (cancel != null && cancel.isCancelled()) {
            throw new IOException("已取消导入");
        }
        File vpnDir = getVpnDir(context);
        File candidate = uniqueTempFile(new File(vpnDir, "mihomo_candidate.yaml"));
        boolean ok = false;
        try {
            writeTextAtomic(candidate, minimalYaml);
            runMihomoDryRunValidation(context, vpnDir, candidate, cancel);
            ok = true;
            return candidate;
        } finally {
            if (!ok && candidate.exists()) {
                //noinspection ResultOfMethodCallIgnored
                candidate.delete();
            }
        }
    }

    public interface CommitGate {
        boolean tryMarkCommitted();
    }

    /**
     * Stage 2 (atomic commit under CONFIG_LOCK + .import.lock):
     * - Acquires CONFIG_LOCK + .import.lock BEFORE entering caller's CommitGate (lifecycleLock),
     *   so UI stop() never waits on disk locks or file copies.
     * - Preserves last-known-good mihomo.yaml.bak across consecutive unconfirmed imports
     *   (only updates backup when current active config is already confirmed healthy).
     * - Assigns a monotonic config generation ID (`active_gen` / `pending_gen`) so VPN start
     *   tasks can only confirm or roll back the exact generation they launched.
     * - Records any existing ADB temp file fingerprint into `.last_import_stamp` so stale
     *   leftover files in `/data/local/tmp` cannot overwrite a newer QR import.
     */
    public static boolean commitValidatedMihomoConfig(Context context, File validatedCandidate, ValidationCancel cancel, CommitGate commitGate) throws IOException {
        synchronized (CONFIG_LOCK) {
            File lockFile = new File(getVpnDir(context), ".import.lock");
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                if (cancel != null && cancel.isCancelled()) {
                    return false;
                }
                File target = getMihomoConfigFile(context);
                File backup = getMihomoBackupFile(context);
                Properties meta = loadProps(getMihomoMetaFile(context));
                long activeGen = parseLongSafe(meta.getProperty("active_gen", "0"));
                long pendingGen = parseLongSafe(meta.getProperty("pending_gen", "0"));

                // Stage backup into a temp file before the final commit gate ONLY if current target is confirmed healthy
                File stagedBackup = null;
                boolean shouldUpdateBackup = (pendingGen == 0L) && target.exists() && target.length() > 32;
                if (shouldUpdateBackup) {
                    stagedBackup = uniqueTempFile(backup);
                    copyFileDirect(target, stagedBackup);
                }

                // Pre-stage and fsync new mihomo.meta BEFORE commitGate/target replacement so disk-full fails cleanly
                File metaFile = getMihomoMetaFile(context);
                long newGen = activeGen + 1L;
                meta.setProperty("active_gen", Long.toString(newGen));
                meta.setProperty("pending_gen", Long.toString(newGen));
                meta.setProperty("installed_at", Long.toString(System.currentTimeMillis()));
                File stagedMeta = writePropsTempChecked(metaFile, meta);

                try {
                    if (cancel != null && cancel.isCancelled()) {
                        return false;
                    }
                    // Final non-blocking commit gate (checks !running || sessionConsumed & flips sessionConsumed=true)
                    if (commitGate != null && !commitGate.tryMarkCommitted()) {
                        return false;
                    }
                    if (stagedBackup != null) {
                        if (!stagedBackup.renameTo(backup)) {
                            copyFileAtomic(stagedBackup, backup);
                        }
                    }
                    if (!validatedCandidate.renameTo(target)) {
                        copyFileAtomic(validatedCandidate, target);
                        //noinspection ResultOfMethodCallIgnored
                        validatedCandidate.delete();
                    }
                    //noinspection ResultOfMethodCallIgnored
                    target.setReadable(false, false);
                    //noinspection ResultOfMethodCallIgnored
                    target.setReadable(true, true);

                    if (!stagedMeta.renameTo(metaFile)) {
                        // Best-effort restore target from backup if metadata rename ever fails
                        if (backup.exists() && backup.length() > 32) {
                            try {
                                copyFileAtomic(backup, target);
                            } catch (IOException ignoredRestore) {
                            }
                        }
                        throw new IOException("Failed to commit config metadata: " + metaFile.getName());
                    }
                    // Record any leftover ADB staging file stamp so an unconsumed temp file cannot overwrite this QR import
                    markExistingAdbTempConsumed(context);
                    return true;
                } finally {
                    if (stagedBackup != null && stagedBackup.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        stagedBackup.delete();
                    }
                    if (stagedMeta.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        stagedMeta.delete();
                    }
                }
            }
        }
    }

    private static void runMihomoDryRunValidation(Context context, File vpnDir, File candidateFile, ValidationCancel cancel) throws IOException {
        File bin = new File(context.getApplicationInfo().nativeLibraryDir, "libmihomo.so");
        if (!bin.exists()) {
            Log.w(TAG, "libmihomo.so not found for dry-run validation; skipping -t check");
            return;
        }
        // Use an isolated temporary working directory so `-t` never contends with live Mihomo's cache.db
        File isoDir = new File(vpnDir, "validate_tmp_" + Process.myPid() + "_" + Thread.currentThread().getId() + "_" + System.nanoTime());
        //noinspection ResultOfMethodCallIgnored
        isoDir.mkdirs();

        java.lang.Process proc = null;
        try {
            if (cancel != null && cancel.isCancelled()) {
                throw new IOException("已取消导入");
            }
            ProcessBuilder pb = new ProcessBuilder(
                    bin.getAbsolutePath(),
                    "-t",
                    "-d", isoDir.getAbsolutePath(),
                    "-f", candidateFile.getAbsolutePath()
            );
            pb.directory(isoDir);
            pb.redirectErrorStream(true);
            Map<String, String> env = pb.environment();
            env.put("GOMEMLIMIT", "44MiB");
            env.put("GOGC", "60");
            env.put("SAFE_PATHS", vpnDir.getAbsolutePath());

            proc = pb.start();
            if (cancel != null) {
                cancel.registerProcess(proc);
                if (cancel.isCancelled()) {
                    proc.destroyForcibly();
                    throw new IOException("已取消导入");
                }
            }

            final java.lang.Process runningProc = proc;
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            Thread reader = new Thread(() -> {
                try (InputStream is = runningProc.getInputStream()) {
                    byte[] buf = new byte[2048];
                    int n;
                    while ((n = is.read(buf)) != -1) {
                        if (baos.size() < 8192) {
                            baos.write(buf, 0, n);
                        }
                    }
                } catch (IOException ignored) {
                }
            }, "mihomo-validate-io");
            reader.start();

            long deadline = System.currentTimeMillis() + 8_000L;
            boolean finished = false;
            while (System.currentTimeMillis() < deadline) {
                if (cancel != null && cancel.isCancelled()) {
                    proc.destroyForcibly();
                    throw new IOException("已取消导入");
                }
                if (proc.waitFor(200, TimeUnit.MILLISECONDS)) {
                    finished = true;
                    break;
                }
            }
            if (!finished) {
                proc.destroyForcibly();
                throw new IOException("代理核心校验超时（超过 8 秒），已保留原有配置");
            }
            reader.join(500L);
            String output = new String(baos.toByteArray(), StandardCharsets.UTF_8).trim();
            if (proc.exitValue() != 0) {
                String snippet = extractLastUsefulLine(output);
                throw new IOException("配置校验失败，已保留原有可用配置" + (snippet.isEmpty() ? "" : ("：" + snippet)));
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (proc != null) {
                proc.destroyForcibly();
            }
            throw new IOException("配置校验被中断");
        } finally {
            if (proc != null && cancel != null) {
                cancel.unregisterProcess(proc);
            }
            deleteRecursively(isoDir);
        }
    }

    private static void deleteRecursively(File f) {
        if (f == null || !f.exists()) {
            return;
        }
        if (f.isDirectory()) {
            File[] children = f.listFiles();
            if (children != null) {
                for (File c : children) {
                    deleteRecursively(c);
                }
            }
        }
        //noinspection ResultOfMethodCallIgnored
        f.delete();
    }

    private static String extractLastUsefulLine(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String[] lines = text.split("\n");
        for (int i = lines.length - 1; i >= 0; i--) {
            String l = lines[i].trim();
            if (!l.isEmpty()) {
                return l.length() > 140 ? l.substring(0, 140) : l;
            }
        }
        return "";
    }

    private static long parseLongSafe(String s) {
        if (s == null || s.trim().isEmpty()) {
            return 0L;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    public static long getActiveConfigGeneration(Context context) {
        Properties meta = loadProps(getMihomoMetaFile(context));
        return parseLongSafe(meta.getProperty("active_gen", "0"));
    }

    /**
     * Called by Z7xVpnService once Mihomo successfully starts and binds its local port.
     * Clears pending_gen ONLY if active_gen still matches launchedGen, preventing a stale
     * startup task from confirming a newer concurrent import.
     */
    public static void confirmConfigHealthyIfGen(Context context, long launchedGen) {
        synchronized (CONFIG_LOCK) {
            File lockFile = new File(getVpnDir(context), ".import.lock");
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                File metaFile = getMihomoMetaFile(context);
                Properties meta = loadProps(metaFile);
                long activeGen = parseLongSafe(meta.getProperty("active_gen", "0"));
                long pendingGen = parseLongSafe(meta.getProperty("pending_gen", "0"));
                if (pendingGen != 0L && activeGen == launchedGen && pendingGen == launchedGen) {
                    meta.setProperty("pending_gen", "0");
                    savePropsChecked(metaFile, meta);
                }
                File legacyPending = getMihomoPendingFile(context);
                if (legacyPending.exists()) {
                    //noinspection ResultOfMethodCallIgnored
                    legacyPending.delete();
                }
            } catch (IOException e) {
                Log.w(TAG, "confirmConfigHealthyIfGen warning", e);
            }
        }
    }

    /**
     * Rolls back to last-known-good mihomo.yaml.bak ONLY if active_gen == launchedGen
     * AND pending_gen == launchedGen (i.e. this exact unconfirmed config failed its first boot).
     * Never overwrites a confirmed working config or a newer concurrently installed config.
     */
    public static boolean restoreBackupIfPendingGen(Context context, long launchedGen) {
        synchronized (CONFIG_LOCK) {
            File lockFile = new File(getVpnDir(context), ".import.lock");
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                File metaFile = getMihomoMetaFile(context);
                Properties meta = loadProps(metaFile);
                long activeGen = parseLongSafe(meta.getProperty("active_gen", "0"));
                long pendingGen = parseLongSafe(meta.getProperty("pending_gen", "0"));
                if (pendingGen == 0L || activeGen != launchedGen || pendingGen != launchedGen) {
                    return false;
                }
                File backup = getMihomoBackupFile(context);
                File target = getMihomoConfigFile(context);
                if (!backup.exists() || backup.length() <= 32) {
                    return false;
                }
                copyFileAtomic(backup, target);
                //noinspection ResultOfMethodCallIgnored
                target.setReadable(false, false);
                //noinspection ResultOfMethodCallIgnored
                target.setReadable(true, true);

                meta.setProperty("active_gen", Long.toString(activeGen + 1L));
                meta.setProperty("pending_gen", "0");
                savePropsChecked(metaFile, meta);
                // Record any leftover ADB staging file stamp so a bad temp file is never replayed on next resume
                markExistingAdbTempConsumed(context);
                return true;
            } catch (IOException e) {
                Log.e(TAG, "Failed restoring mihomo backup config", e);
                return false;
            }
        }
    }

    public static boolean importFromTempIfPresent(Context context) {
        synchronized (CONFIG_LOCK) {
            File lockFile = new File(getVpnDir(context), ".import.lock");
            try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
                 FileChannel ch = raf.getChannel();
                 FileLock ignored = ch.lock()) {
                File temp = new File(ADB_IMPORT_TEMP_PATH);
                if (!temp.exists() || !temp.canRead() || temp.length() <= 32) {
                    return false;
                }
                File marker = new File(getVpnDir(context), ".last_import_stamp");
                String rawSha256 = sha256File(temp);
                String importStamp = temp.lastModified() + ":" + temp.length() + ":" + rawSha256;
                File target = getMihomoConfigFile(context);
                if (target.exists() && target.length() > 32 && marker.exists()) {
                    Properties mp = loadProps(marker);
                    if (importStamp.equals(mp.getProperty("stamp", ""))) {
                        return false;
                    }
                }

                File metaFile = getMihomoMetaFile(context);
                Properties meta = loadProps(metaFile);
                long activeGen = parseLongSafe(meta.getProperty("active_gen", "0"));
                long pendingGen = parseLongSafe(meta.getProperty("pending_gen", "0"));

                // Pre-stage and fsync new mihomo.meta before replacing target so disk-full fails safely
                long newGen = activeGen + 1L;
                meta.setProperty("active_gen", Long.toString(newGen));
                meta.setProperty("pending_gen", Long.toString(newGen));
                meta.setProperty("installed_at", Long.toString(System.currentTimeMillis()));
                File stagedMeta = writePropsTempChecked(metaFile, meta);
                try {
                    // Preserve last-known-good backup if current config has not yet been confirmed healthy
                    if (pendingGen == 0L && target.exists() && target.length() > 32) {
                        copyFileAtomic(target, getMihomoBackupFile(context));
                    }
                    copyFileAtomic(temp, target);
                    //noinspection ResultOfMethodCallIgnored
                    target.setReadable(false, false);
                    //noinspection ResultOfMethodCallIgnored
                    target.setReadable(true, true);

                    if (!stagedMeta.renameTo(metaFile)) {
                        throw new IOException("Failed to commit config metadata: " + metaFile.getName());
                    }

                    Properties mp = new Properties();
                    mp.setProperty("stamp", importStamp);
                    savePropsChecked(marker, mp);
                    Log.i(TAG, "ADB_IMPORT_OK gen=" + newGen + " stamp=" + importStamp);
                    return true;
                } finally {
                    if (stagedMeta.exists()) {
                        //noinspection ResultOfMethodCallIgnored
                        stagedMeta.delete();
                    }
                }
            } catch (IOException e) {
                Log.e(TAG, "Failed to import config from temp", e);
                return false;
            }
        }
    }

    public static void ensureHevConfig(Context context) throws IOException {
        String yaml = "tunnel:\n"
                + "  name: tun0\n"
                + "  mtu: 1500\n"
                + "  multi-queue: false\n"
                + "  ipv4: 10.233.233.1\n\n"
                + "socks5:\n"
                + "  port: " + SOCKS_PORT + "\n"
                + "  address: 127.0.0.1\n"
                + "  udp: 'udp'\n\n"
                + "mapdns:\n"
                + "  address: 10.233.233.2\n"
                + "  port: 53\n"
                + "  network: 198.18.0.0\n"
                + "  netmask: 255.254.0.0\n"
                + "  cache-size: 4000\n\n"
                + "misc:\n"
                + "  task-stack-size: 86016\n"
                + "  tcp-buffer-size: 32768\n"
                + "  max-session-count: 64\n"
                + "  connect-timeout: 10000\n"
                + "  tcp-read-write-timeout: 300000\n"
                + "  udp-read-write-timeout: 60000\n"
                + "  log-level: warn\n";
        writeTextAtomic(getHevConfigFile(context), yaml);
    }

    public static Properties loadProps(File file) {
        Properties props = new Properties();
        if (!file.exists()) {
            return props;
        }
        try (FileInputStream in = new FileInputStream(file);
             InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            props.load(reader);
        } catch (IOException e) {
            Log.w(TAG, "loadProps failed: " + file.getName(), e);
        }
        return props;
    }

    public static void saveProps(File file, Properties props) {
        try {
            savePropsChecked(file, props);
        } catch (IOException e) {
            Log.w(TAG, "saveProps failed: " + file.getName(), e);
        }
    }

    private static File writePropsTempChecked(File target, Properties props) throws IOException {
        File tmp = uniqueTempFile(target);
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            props.store(out, null);
            out.getFD().sync();
            return tmp;
        } catch (IOException e) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw e;
        }
    }

    private static void savePropsChecked(File file, Properties props) throws IOException {
        File tmp = writePropsTempChecked(file, props);
        if (!tmp.renameTo(file)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Failed to atomically rename " + tmp.getName() + " to " + file.getName());
        }
    }

    // -------------------------------------------------------------------------
    // P2: Dynamic Per-App Proxy Whitelist
    // -------------------------------------------------------------------------

    public static Set<String> getAllowedApps(Context context) {
        return extractAllowedApps(context, loadProps(getPrefsFile(context)));
    }

    public static Set<String> extractAllowedApps(Context context, Properties p) {
        String selfPkg = context.getPackageName();
        String raw = p.getProperty("allowed_apps", null);
        Set<String> result = new LinkedHashSet<>();

        if (raw == null) {
            result.add(NETFLIX_PKG);
            result.add(NETFLIX_TV_PKG);
            if ("true".equals(p.getProperty("include_youtube", "true"))) {
                result.add(YOUTUBE_PKG);
                result.add(YOUTUBE_TV_PKG);
            }
            return result;
        }

        for (String item : raw.split(",")) {
            String pkg = item.trim();
            if (!pkg.isEmpty() && !pkg.equals(selfPkg)) {
                result.add(pkg);
            }
        }
        return result;
    }

    public static String formatAllowedAppsSignature(Set<String> pkgs) {
        if (pkgs == null || pkgs.isEmpty()) {
            return "";
        }
        List<String> sorted = new ArrayList<>();
        for (String s : pkgs) {
            if (s != null && !s.trim().isEmpty()) {
                sorted.add(s.trim());
            }
        }
        Collections.sort(sorted);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < sorted.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(sorted.get(i));
        }
        return sb.toString();
    }

    public static void setAllowedApps(Context context, Set<String> pkgs) {
        String selfPkg = context.getPackageName();
        StringBuilder sb = new StringBuilder();
        if (pkgs != null) {
            for (String item : pkgs) {
                if (item == null) continue;
                String pkg = item.trim();
                if (pkg.isEmpty() || pkg.equals(selfPkg)) continue;
                if (sb.length() > 0) sb.append(',');
                sb.append(pkg);
            }
        }
        final String encoded = sb.toString();
        updatePrefs(context, p -> p.setProperty("allowed_apps", encoded));
    }

    // -------------------------------------------------------------------------
    // P3: Customizable TV Remote Keybindings (with bidirectional conflict guard)
    // -------------------------------------------------------------------------

    public static boolean isProtectedKeyCode(int keyCode) {
        return keyCode <= 0
                || keyCode == KeyEvent.KEYCODE_DPAD_UP
                || keyCode == KeyEvent.KEYCODE_DPAD_DOWN
                || keyCode == KeyEvent.KEYCODE_DPAD_LEFT
                || keyCode == KeyEvent.KEYCODE_DPAD_RIGHT
                || keyCode == KeyEvent.KEYCODE_DPAD_CENTER
                || keyCode == KeyEvent.KEYCODE_ENTER
                || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
                || keyCode == KeyEvent.KEYCODE_BACK
                || keyCode == KeyEvent.KEYCODE_HOME
                || keyCode == KeyEvent.KEYCODE_POWER
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_VOLUME_MUTE
                || keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;
    }

    public static int getRemoteActionKey(Context context) {
        return extractRemoteActionKey(loadProps(getPrefsFile(context)));
    }

    public static int extractRemoteActionKey(Properties p) {
        try {
            int code = Integer.parseInt(p.getProperty("remote_action_key", Integer.toString(KeyEvent.KEYCODE_MENU)));
            return isProtectedKeyCode(code) ? KeyEvent.KEYCODE_MENU : code;
        } catch (NumberFormatException e) {
            return KeyEvent.KEYCODE_MENU;
        }
    }

    public static boolean setRemoteActionKey(Context context, int keyCode) {
        if (isProtectedKeyCode(keyCode)) {
            return false;
        }
        updatePrefs(context, p -> {
            // Read previous search key BEFORE overwriting action key (otherwise extractRemoteSearchKey masks it to 0)
            int oldSearch = extractRemoteSearchKey(p);
            p.setProperty("remote_action_key", Integer.toString(keyCode));
            if (oldSearch == keyCode) {
                p.setProperty("remote_search_key", "0");
            }
        });
        return true;
    }

    public static int getRemoteSearchKey(Context context) {
        return extractRemoteSearchKey(loadProps(getPrefsFile(context)));
    }

    public static int extractRemoteSearchKey(Properties p) {
        try {
            int code = Integer.parseInt(p.getProperty("remote_search_key", "0"));
            if (code == 0 || isProtectedKeyCode(code) || code == extractRemoteActionKey(p)) {
                return 0;
            }
            return code;
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Returns true if saved; returns false if protected or colliding with the current Action Key.
     */
    public static boolean setRemoteSearchKey(Context context, int keyCode) {
        if (keyCode != 0 && isProtectedKeyCode(keyCode)) {
            return false;
        }
        final boolean[] ok = new boolean[]{true};
        updatePrefs(context, p -> {
            if (keyCode != 0 && keyCode == extractRemoteActionKey(p)) {
                ok[0] = false;
                return;
            }
            p.setProperty("remote_search_key", Integer.toString(keyCode));
        });
        return ok[0];
    }

    public static void resetRemoteKeys(Context context) {
        updatePrefs(context, p -> {
            p.setProperty("remote_action_key", Integer.toString(KeyEvent.KEYCODE_MENU));
            p.setProperty("remote_search_key", "0");
        });
    }

    public static String formatKeyCodeLabel(int keyCode) {
        if (keyCode <= 0) {
            return "未单独绑定（长按功能键触发）";
        }
        switch (keyCode) {
            case KeyEvent.KEYCODE_MENU: return "菜单键 (MENU)";
            case KeyEvent.KEYCODE_INFO: return "信息键 (INFO)";
            case KeyEvent.KEYCODE_GUIDE: return "节目指南键 (GUIDE)";
            case KeyEvent.KEYCODE_CAPTIONS: return "字幕键 (CAPTIONS)";
            case KeyEvent.KEYCODE_PROG_RED: return "红色功能键 (RED)";
            case KeyEvent.KEYCODE_PROG_GREEN: return "绿色功能键 (GREEN)";
            case KeyEvent.KEYCODE_PROG_YELLOW: return "黄色功能键 (YELLOW)";
            case KeyEvent.KEYCODE_PROG_BLUE: return "蓝色功能键 (BLUE)";
            case KeyEvent.KEYCODE_BOOKMARK: return "书签键 (BOOKMARK)";
            case KeyEvent.KEYCODE_SEARCH: return "搜索键 (SEARCH)";
            case KeyEvent.KEYCODE_STAR: return "星号键 (*)";
            case KeyEvent.KEYCODE_SETTINGS: return "设置键 (SETTINGS)";
            default:
                String raw = KeyEvent.keyCodeToString(keyCode);
                if (raw.startsWith("KEYCODE_")) {
                    raw = raw.substring("KEYCODE_".length());
                }
                return raw + " (#" + keyCode + ")";
        }
    }

    public static String getSelectedNode(Context context) {
        return loadProps(getPrefsFile(context)).getProperty("selected_node", "");
    }

    public static void setSelectedNode(Context context, String nodeName) {
        final String clean = nodeName == null ? "" : nodeName;
        updatePrefs(context, p -> p.setProperty("selected_node", clean));
    }

    public static void setPendingSearchQuery(Context context, String query) {
        final String clean = query == null ? "" : query.trim();
        updatePrefs(context, p -> {
            p.setProperty("pending_search_query", clean);
            p.setProperty("pending_search_ts", Long.toString(System.currentTimeMillis()));
        });
    }

    public static String consumePendingSearchQuery(Context context) {
        final String[] out = new String[]{""};
        updatePrefs(context, p -> {
            String q = p.getProperty("pending_search_query", "").trim();
            if (q.isEmpty()) {
                return;
            }
            long ts = 0L;
            try {
                ts = Long.parseLong(p.getProperty("pending_search_ts", "0"));
            } catch (NumberFormatException ignored) {
            }
            p.setProperty("pending_search_query", "");
            if (System.currentTimeMillis() - ts <= 30_000L) {
                out[0] = q;
            }
        });
        return out[0];
    }

    public static void writeTextAtomic(File file, String content) throws IOException {
        File tmp = uniqueTempFile(file);
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(content.getBytes(StandardCharsets.UTF_8));
            out.getFD().sync();
        }
        if (!tmp.renameTo(file)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Failed to rename " + tmp + " to " + file);
        }
    }

    private static void copyFileDirect(File src, File dst) throws IOException {
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(dst)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.getFD().sync();
        }
    }

    private static void copyFileAtomic(File src, File dst) throws IOException {
        File tmp = uniqueTempFile(dst);
        try (FileInputStream in = new FileInputStream(src);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
            out.getFD().sync();
        }
        if (!tmp.renameTo(dst)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            throw new IOException("Failed to rename " + tmp + " to " + dst);
        }
    }

    private static void markExistingAdbTempConsumed(Context context) {
        try {
            File temp = new File(ADB_IMPORT_TEMP_PATH);
            if (!temp.exists() || !temp.canRead() || temp.length() <= 32) {
                return;
            }
            String stamp = temp.lastModified() + ":" + temp.length() + ":" + sha256File(temp);
            Properties mp = new Properties();
            mp.setProperty("stamp", stamp);
            saveProps(new File(getVpnDir(context), ".last_import_stamp"), mp);
        } catch (Throwable ignored) {
        }
    }

    private static String sha256File(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                md.update(buf, 0, n);
            }
            byte[] digest = md.digest();
            StringBuilder sb = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                sb.append(String.format(Locale.US, "%02x", b & 0xFF));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IOException("SHA-256 failed", e);
        }
    }

    private static String readFileUtf8(File file) throws IOException {
        try (FileInputStream in = new FileInputStream(file);
             ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    public static long readProcessRssKb(int pid) {
        String path = pid <= 0 ? "/proc/self/status" : ("/proc/" + pid + "/status");
        File f = new File(path);
        if (!f.exists()) {
            return 0L;
        }
        long vmRss = 0L;
        long rssAnon = -1L;
        try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(f), StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) {
                if (line.startsWith("RssAnon:")) {
                    String num = line.replace("RssAnon:", "").replace("kB", "").trim();
                    rssAnon = Long.parseLong(num);
                } else if (line.startsWith("VmRSS:")) {
                    String num = line.replace("VmRSS:", "").replace("kB", "").trim();
                    vmRss = Long.parseLong(num);
                }
            }
        } catch (Exception ignored) {
        }
        return rssAnon >= 0L ? rssAnon : vmRss;
    }
}
