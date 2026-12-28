package com.z7x.netflixcompanion;

import android.content.Context;
import android.os.Process;
import android.util.Log;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.RandomAccessFile;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.util.Properties;

public final class VpnConfigManager {
    private static final String TAG = "Z7xVpnCfg";
    public static final int SOCKS_PORT = 18798;
    public static final int CONTROLLER_PORT = 18799;
    public static final String NETFLIX_PKG = "com.netflix.mediaclient";
    public static final String NETFLIX_TV_PKG = "com.netflix.ninja";
    public static final String YOUTUBE_PKG = "com.google.android.youtube";
    public static final String YOUTUBE_TV_PKG = "com.google.android.youtube.tv";
    public static final String ADB_IMPORT_TEMP_PATH = "/data/local/tmp/_z7x_import.yaml";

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

    public static synchronized boolean importFromTempIfPresent(Context context) {
        File lockFile = new File(getVpnDir(context), ".import.lock");
        try (RandomAccessFile raf = new RandomAccessFile(lockFile, "rw");
             FileChannel ch = raf.getChannel();
             FileLock ignored = ch.lock()) {
            File temp = new File(ADB_IMPORT_TEMP_PATH);
            if (!temp.exists() || !temp.canRead() || temp.length() <= 32) {
                return false;
            }
            // Prevent redundant re-import if content size & mtime already imported
            File marker = new File(getVpnDir(context), ".last_import_stamp");
            String stamp = temp.lastModified() + ":" + temp.length();
            File target = getMihomoConfigFile(context);
            if (target.exists() && target.length() == temp.length() && marker.exists()) {
                Properties mp = loadProps(marker);
                if (stamp.equals(mp.getProperty("stamp", ""))) {
                    return false;
                }
            }

            File tmpOut = uniqueTempFile(target);
            try (FileInputStream in = new FileInputStream(temp);
                 FileOutputStream out = new FileOutputStream(tmpOut)) {
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                }
                out.getFD().sync();
            }
            // POSIX atomic rename replaces target without non-existence gap
            boolean renamed = tmpOut.renameTo(target);
            if (!renamed) {
                //noinspection ResultOfMethodCallIgnored
                tmpOut.delete();
                return false;
            }
            //noinspection ResultOfMethodCallIgnored
            target.setReadable(false, false);
            //noinspection ResultOfMethodCallIgnored
            target.setReadable(true, true);

            Properties mp = new Properties();
            mp.setProperty("stamp", stamp);
            saveProps(marker, mp);
            return true;
        } catch (IOException e) {
            Log.e(TAG, "Failed to import config from temp", e);
            return false;
        }
    }

    public static void ensureHevConfig(Context context) throws IOException {
        // Tuned specifically for 2GB RAM Android 9 (Linux 4.9) + hev-socks5-tunnel 2.18.0:
        // - mtu: 1500 ensures order-0 (<4KB page) /dev/net/tun skb allocations (zero ENOBUFS under memory fragmentation)
        // - task-stack-size: 86016 meets official 2.18.0 stack requirement with ample margin over 32KB TCP buffer
        // - tcp-buffer-size: 32768 halves per-session lwIP PBUF_RAM pressure while sustaining HD video throughput
        // - max-session-count: 64 prevents unbounded lwIP pool exhaustion during CDN connection bursts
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

    public static synchronized Properties loadProps(File file) {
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

    public static synchronized void saveProps(File file, Properties props) {
        File tmp = uniqueTempFile(file);
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            props.store(out, null);
            out.getFD().sync();
        } catch (IOException e) {
            Log.w(TAG, "saveProps failed: " + file.getName(), e);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return;
        }
        if (!tmp.renameTo(file)) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
        }
    }

    public static boolean isIncludeYoutube(Context context) {
        return "true".equals(loadProps(getPrefsFile(context)).getProperty("include_youtube", "true"));
    }

    public static void setIncludeYoutube(Context context, boolean enabled) {
        Properties p = loadProps(getPrefsFile(context));
        p.setProperty("include_youtube", Boolean.toString(enabled));
        saveProps(getPrefsFile(context), p);
    }

    public static boolean isAutoSkipIntro(Context context) {
        return "true".equals(loadProps(getPrefsFile(context)).getProperty("auto_skip_intro", "true"));
    }

    public static void setAutoSkipIntro(Context context, boolean enabled) {
        Properties p = loadProps(getPrefsFile(context));
        p.setProperty("auto_skip_intro", Boolean.toString(enabled));
        saveProps(getPrefsFile(context), p);
    }

    public static String getSelectedNode(Context context) {
        return loadProps(getPrefsFile(context)).getProperty("selected_node", "");
    }

    public static void setSelectedNode(Context context, String nodeName) {
        Properties p = loadProps(getPrefsFile(context));
        p.setProperty("selected_node", nodeName == null ? "" : nodeName);
        saveProps(getPrefsFile(context), p);
    }

    public static void setPendingSearchQuery(Context context, String query) {
        Properties p = loadProps(getPrefsFile(context));
        p.setProperty("pending_search_query", query == null ? "" : query.trim());
        p.setProperty("pending_search_ts", Long.toString(System.currentTimeMillis()));
        saveProps(getPrefsFile(context), p);
    }

    public static synchronized String consumePendingSearchQuery(Context context) {
        File file = getPrefsFile(context);
        Properties p = loadProps(file);
        String q = p.getProperty("pending_search_query", "").trim();
        if (q.isEmpty()) {
            return "";
        }
        long ts = 0L;
        try {
            ts = Long.parseLong(p.getProperty("pending_search_ts", "0"));
        } catch (NumberFormatException ignored) {
        }
        p.setProperty("pending_search_query", "");
        saveProps(file, p);
        if (System.currentTimeMillis() - ts > 30_000L) {
            return "";
        }
        return q;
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
