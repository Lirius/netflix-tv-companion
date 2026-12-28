package com.z7x.netflixcompanion;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

public final class MihomoApiClient {
    private static final String BASE_URL = "http://127.0.0.1:" + VpnConfigManager.CONTROLLER_PORT;

    public static final class ProxyGroupInfo {
        public String current = "";
        public final List<String> all = new ArrayList<>();
        public final Map<String, Integer> delays = new HashMap<>();
        public String autoResolvedNow = "";
    }

    private MihomoApiClient() {
    }

    private static String resolveSecret(Context context) {
        return context != null ? VpnConfigManager.getOrCreateControllerSecret(context) : "";
    }

    public static boolean isControllerAlive(Context context) {
        try {
            String res = request("GET", BASE_URL + "/version", null, 1200, resolveSecret(context));
            return res != null && res.contains("version");
        } catch (Exception e) {
            return false;
        }
    }

    public static ProxyGroupInfo fetchProxyGroup(Context context) throws Exception {
        String raw = request("GET", BASE_URL + "/proxies", null, 2500, resolveSecret(context));
        ProxyGroupInfo info = new ProxyGroupInfo();
        if (raw == null || raw.isEmpty()) {
            return info;
        }
        JSONObject root = new JSONObject(raw);
        JSONObject proxies = root.optJSONObject("proxies");
        if (proxies == null) {
            return info;
        }

        JSONObject autoGroup = proxies.optJSONObject("⚡ 自动优选");
        if (autoGroup != null) {
            info.autoResolvedNow = autoGroup.optString("now", "");
        }

        JSONObject group = proxies.optJSONObject("PROXY");
        if (group == null) {
            group = proxies.optJSONObject("GLOBAL");
        }
        if (group == null) {
            return info;
        }

        info.current = group.optString("now", "");
        JSONArray arr = group.optJSONArray("all");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String name = arr.optString(i, "");
                if (name.isEmpty() || "DIRECT".equals(name) || "REJECT".equals(name)) {
                    continue;
                }
                info.all.add(name);
                JSONObject item = proxies.optJSONObject(name);
                if (item != null) {
                    JSONArray history = item.optJSONArray("history");
                    if (history != null && history.length() > 0) {
                        JSONObject last = history.optJSONObject(history.length() - 1);
                        if (last != null) {
                            info.delays.put(name, last.optInt("delay", 0));
                        }
                    }
                }
            }
        }
        return info;
    }

    public static boolean selectNode(Context context, String nodeName) {
        if (nodeName == null || nodeName.isEmpty()) {
            return false;
        }
        try {
            JSONObject body = new JSONObject();
            body.put("name", nodeName);
            request("PUT", BASE_URL + "/proxies/PROXY", body.toString(), 2500, resolveSecret(context));
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    public static void triggerGroupDelayTest(Context context) {
        try {
            String encodedGroup = URLEncoder.encode("PROXY", "UTF-8").replace("+", "%20");
            String testUrl = URLEncoder.encode("http://www.gstatic.com/generate_204", "UTF-8");
            request("GET", BASE_URL + "/group/" + encodedGroup + "/delay?url=" + testUrl + "&timeout=4000",
                    null, 5500, resolveSecret(context));
        } catch (Exception ignored) {
        }
    }

    public static void closeAllConnections(Context context) {
        try {
            request("DELETE", BASE_URL + "/connections", null, 2000, resolveSecret(context));
        } catch (Exception ignored) {
        }
    }

    private static String request(String method, String urlStr, String jsonBody, int timeoutMs, String secret) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(urlStr).openConnection();
        try {
            conn.setRequestMethod(method);
            conn.setConnectTimeout(timeoutMs);
            conn.setReadTimeout(timeoutMs);
            conn.setUseCaches(false);
            if (secret != null && !secret.isEmpty()) {
                conn.setRequestProperty("Authorization", "Bearer " + secret);
            }
            if (jsonBody != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json; charset=UTF-8");
                byte[] bytes = jsonBody.getBytes(StandardCharsets.UTF_8);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(bytes);
                }
            }
            int code = conn.getResponseCode();
            InputStream is = (code >= 200 && code < 400) ? conn.getInputStream() : conn.getErrorStream();
            if (is == null) {
                return "";
            }
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) != -1) {
                baos.write(buf, 0, n);
            }
            is.close();
            if (code >= 400) {
                throw new Exception("HTTP " + code + ": " + new String(baos.toByteArray(), StandardCharsets.UTF_8));
            }
            return new String(baos.toByteArray(), StandardCharsets.UTF_8);
        } finally {
            conn.disconnect();
        }
    }
}
