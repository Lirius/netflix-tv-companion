package com.z7x.netflixcompanion;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure-Java zero-dependency Clash/Mihomo YAML normalizer.
 * Extracts valid proxy definitions from full Clash profiles (inline flow or multi-line block YAML)
 * or remote Clash subscription URLs, validates supported proxy types, strips info/expiry banners,
 * and emits our minimal zero-GeoIP mihomo.yaml tailored for low-RAM Android TVs and projectors.
 */
public final class ClashYamlConverter {
    private static final int MAX_DOWNLOAD_BYTES = 2 * 1024 * 1024; // 2 MiB hard safety cap
    private static final int HTTP_TIMEOUT_MS = 12_000;

    private static final Set<String> SUPPORTED_TYPES = new HashSet<>(Arrays.asList(
            "ss", "ssr", "vmess", "vless", "trojan",
            "hysteria", "hysteria2", "tuic", "wireguard", "anytls", "socks5", "http"
    ));

    private static final String[] INFO_KEYWORDS = {
            "剩余流量", "套餐到期", "到期", "官网", "网址", "群组", "公告",
            "重置", "备用", "失联", "expire", "traffic", "website"
    };

    private static final Pattern TOP_LEVEL_KEY = Pattern.compile("^[A-Za-z0-9_-]+\\s*:.*");
    private static final Pattern PROXIES_HEADER = Pattern.compile("^proxies\\s*:\\s*(#.*)?$");
    private static final Pattern BASE64_PATTERN = Pattern.compile("^[A-Za-z0-9+/=\\r\\n\\s_-]{24,}$");

    private static final Pattern WORD_SG = Pattern.compile("(^|[^a-z])sg([^a-z]|$)");
    private static final Pattern WORD_TW = Pattern.compile("(^|[^a-z])tw([^a-z]|$)");
    private static final Pattern WORD_HK = Pattern.compile("(^|[^a-z])hk([^a-z]|$)");
    private static final Pattern WORD_JP = Pattern.compile("(^|[^a-z])jp([^a-z]|$)");
    private static final Pattern WORD_US = Pattern.compile("(^|[^a-z])us([^a-z]|$)");

    public interface CancelSignal {
        boolean isCancelled();
        void registerConnection(HttpURLConnection conn);
        void unregisterConnection(HttpURLConnection conn);
    }

    public static final class ConvertResult {
        public final String minimalYaml;
        public final int nodeCount;

        public ConvertResult(String minimalYaml, int nodeCount) {
            this.minimalYaml = minimalYaml;
            this.nodeCount = nodeCount;
        }
    }

    private ClashYamlConverter() {
    }

    public static ConvertResult fetchAndConvertSubscription(String urlStr, String controllerSecret, CancelSignal cancel) throws IOException {
        if (urlStr == null) {
            throw new IOException("订阅链接不能为空");
        }
        String trimmed = urlStr.trim();
        if (!trimmed.startsWith("http://") && !trimmed.startsWith("https://")) {
            throw new IOException("订阅链接必须以 http:// 或 https:// 开头");
        }
        String raw = downloadTextWithRedirects(trimmed, 4, cancel);
        return convertRawYaml(raw, controllerSecret);
    }

    public static ConvertResult convertRawYaml(String rawText) throws IOException {
        return convertRawYaml(rawText, "");
    }

    private static String downloadTextWithRedirects(String urlStr, int maxRedirects, CancelSignal cancel) throws IOException {
        String current = urlStr;
        boolean startedHttps = current.toLowerCase(Locale.US).startsWith("https://");

        for (int i = 0; i <= maxRedirects; i++) {
            if (cancel != null && cancel.isCancelled()) {
                throw new IOException("已取消导入");
            }
            HttpURLConnection conn = (HttpURLConnection) new URL(current).openConnection();
            if (cancel != null) {
                cancel.registerConnection(conn);
                if (cancel.isCancelled()) {
                    conn.disconnect();
                    throw new IOException("已取消导入");
                }
            }
            try {
                conn.setRequestMethod("GET");
                conn.setInstanceFollowRedirects(false);
                conn.setConnectTimeout(HTTP_TIMEOUT_MS);
                conn.setReadTimeout(HTTP_TIMEOUT_MS);
                conn.setRequestProperty("User-Agent", "clash-verge/v2.0.0");
                conn.setRequestProperty("Accept", "*/*");

                int code = conn.getResponseCode();
                if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
                    String loc = conn.getHeaderField("Location");
                    if (loc == null || loc.trim().isEmpty()) {
                        throw new IOException("订阅重定向缺少 Location");
                    }
                    URL nextUrl = new URL(new URL(current), loc.trim());
                    String proto = nextUrl.getProtocol().toLowerCase(Locale.US);
                    if (!"http".equals(proto) && !"https".equals(proto)) {
                        throw new IOException("不支持的重定向协议: " + proto);
                    }
                    // Block HTTPS -> HTTP downgrade redirect
                    if (startedHttps && "http".equals(proto)) {
                        throw new IOException("安全拦截：拒绝将 HTTPS 订阅重定向降级为 HTTP 明文");
                    }
                    current = nextUrl.toString();
                    continue;
                }
                if (code < 200 || code >= 300) {
                    throw new IOException("订阅下载失败 (HTTP " + code + ")");
                }
                try (InputStream is = conn.getInputStream();
                     ByteArrayOutputStream baos = new ByteArrayOutputStream()) {
                    byte[] buf = new byte[8192];
                    int n;
                    int total = 0;
                    while ((n = is.read(buf)) != -1) {
                        if (cancel != null && cancel.isCancelled()) {
                            throw new IOException("已取消导入");
                        }
                        total += n;
                        if (total > MAX_DOWNLOAD_BYTES) {
                            throw new IOException("订阅文件超过 2MB 上限");
                        }
                        baos.write(buf, 0, n);
                    }
                    return new String(baos.toByteArray(), StandardCharsets.UTF_8);
                }
            } finally {
                if (cancel != null) {
                    cancel.unregisterConnection(conn);
                }
                conn.disconnect();
            }
        }
        throw new IOException("订阅重定向次数过多");
    }

    public static ConvertResult convertRawYaml(String rawText, String controllerSecret) throws IOException {
        if (rawText == null || rawText.trim().isEmpty()) {
            throw new IOException("配置内容为空");
        }
        String clean = rawText.startsWith("\uFEFF") ? rawText.substring(1) : rawText;
        String[] lines = clean.replace("\r\n", "\n").replace('\r', '\n').split("\n");

        boolean inProxies = false;
        int itemIndent = -1;
        List<List<String>> rawItems = new ArrayList<>();
        List<String> currentItem = null;

        for (String line : lines) {
            String trimmed = line.trim();
            if (!inProxies) {
                if (PROXIES_HEADER.matcher(line).matches()) {
                    inProxies = true;
                }
                continue;
            }
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            int indent = countLeadingSpaces(line);
            if (indent == 0 && !trimmed.startsWith("-") && TOP_LEVEL_KEY.matcher(line).matches()) {
                break;
            }
            // Support `- { ... }`, `- name: ...`, AND bare `-` followed by indented keys on next lines
            if (trimmed.equals("-") || trimmed.startsWith("- ") || trimmed.startsWith("-{")) {
                if (itemIndent < 0) {
                    itemIndent = indent;
                }
                if (indent == itemIndent) {
                    if (currentItem != null) {
                        rawItems.add(currentItem);
                    }
                    currentItem = new ArrayList<>();
                    currentItem.add(line);
                    continue;
                }
            }
            if (currentItem != null) {
                currentItem.add(line);
            }
        }
        if (currentItem != null) {
            rawItems.add(currentItem);
        }

        if (rawItems.isEmpty()) {
            String trimmedAll = clean.trim();
            if (!trimmedAll.contains("proxies:") && !trimmedAll.contains(": ") && BASE64_PATTERN.matcher(trimmedAll).matches()) {
                throw new IOException("该链接返回的是通用 Base64 订阅，请在机场面板复制「Clash / Mihomo」专用订阅链接");
            }
            throw new IOException("未检测到有效的 Clash proxies 节点列表（仅支持 Clash/Mihomo YAML 格式）");
        }

        StringBuilder proxiesOut = new StringBuilder();
        Set<String> uniqueNames = new LinkedHashSet<>();

        for (List<String> item : rawItems) {
            String name = extractScalarField(item, "name");
            String type = extractScalarField(item, "type");
            String server = extractScalarField(item, "server");
            if (name == null || name.isEmpty() || isInfoBanner(name)) {
                continue;
            }
            if (type == null || !SUPPORTED_TYPES.contains(type.trim().toLowerCase(Locale.US))) {
                continue;
            }
            if (server == null || server.trim().isEmpty()) {
                continue;
            }
            if (!uniqueNames.add(name)) {
                continue;
            }
            int baseIndent = countLeadingSpaces(item.get(0));
            for (String l : item) {
                int curIndent = countLeadingSpaces(l);
                int relIndent = Math.max(0, curIndent - baseIndent);
                proxiesOut.append("  ");
                for (int s = 0; s < relIndent; s++) {
                    proxiesOut.append(' ');
                }
                proxiesOut.append(l.substring(curIndent)).append('\n');
            }
        }

        if (uniqueNames.isEmpty()) {
            throw new IOException("未找到可用的代理节点（缺少有效的 name / type / server 字段或协议不受支持）");
        }

        List<String> ordered = sortStreamingPriority(new ArrayList<>(uniqueNames));
        StringBuilder yaml = new StringBuilder(proxiesOut.length() + ordered.size() * 48 + 512);
        yaml.append("mixed-port: ").append(VpnConfigManager.SOCKS_PORT).append('\n');
        yaml.append("allow-lan: false\n");
        yaml.append("bind-address: 127.0.0.1\n");
        yaml.append("mode: rule\n");
        yaml.append("ipv6: false\n");
        yaml.append("log-level: warning\n");
        yaml.append("external-controller: 127.0.0.1:").append(VpnConfigManager.CONTROLLER_PORT).append('\n');
        if (controllerSecret != null && !controllerSecret.isEmpty()) {
            yaml.append("secret: ").append(yamlDoubleQuote(controllerSecret)).append('\n');
        }
        yaml.append("profile:\n");
        yaml.append("  store-selected: true\n");
        yaml.append("  store-fake-ip: false\n");
        yaml.append("dns:\n");
        yaml.append("  enable: false\n");
        yaml.append("proxies:\n");
        yaml.append(proxiesOut);
        yaml.append("proxy-groups:\n");
        yaml.append("  - name: PROXY\n");
        yaml.append("    type: select\n");
        yaml.append("    proxies:\n");
        yaml.append("      - \"⚡ 自动优选\"\n");
        for (String name : ordered) {
            yaml.append("      - ").append(yamlDoubleQuote(name)).append('\n');
        }
        yaml.append("  - name: \"⚡ 自动优选\"\n");
        yaml.append("    type: url-test\n");
        yaml.append("    url: https://www.netflix.com/title/80057281\n");
        yaml.append("    interval: 180\n");
        yaml.append("    tolerance: 80\n");
        yaml.append("    lazy: false\n");
        yaml.append("    proxies:\n");
        for (String name : ordered) {
            yaml.append("      - ").append(yamlDoubleQuote(name)).append('\n');
        }
        yaml.append("rules:\n");
        yaml.append("  - NETWORK,UDP,REJECT\n");
        yaml.append("  - DOMAIN-KEYWORD,ipv6-,REJECT\n");
        yaml.append("  - MATCH,PROXY\n");

        return new ConvertResult(yaml.toString(), ordered.size());
    }

    /**
     * Accurately extracts a top-level scalar field (e.g. name, type, server) from either a
     * YAML flow-mapping item (`- {name: "...", type: vless}`) or block-mapping item, properly
     * handling quoted keys (`"name":`), single-quote `''` escapes, double-quote Unicode/quote escapes,
     * leading/trailing spaces inside quotes, and unquoted `#` inside values (`HK#01`).
     */
    static String extractScalarField(List<String> item, String fieldKey) {
        if (item == null || item.isEmpty()) {
            return null;
        }
        String firstTrim = item.get(0).trim();
        if (firstTrim.startsWith("-{") || firstTrim.startsWith("- {")) {
            StringBuilder joined = new StringBuilder();
            for (String l : item) {
                joined.append(l.trim()).append(' ');
            }
            int brace = joined.indexOf("{");
            if (brace >= 0) {
                return extractFromFlowMapping(joined.substring(brace), fieldKey);
            }
        }

        // Block-mapping lines: only match top-level keys of the proxy item (skip deeply nested sub-mappings)
        int baseIndent = countLeadingSpaces(item.get(0));
        int expectedKeyIndent = -1;
        for (int idx = 0; idx < item.size(); idx++) {
            String line = item.get(idx);
            String trimmed = line.trim();
            if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                continue;
            }
            String keyPart = trimmed;
            int lineIndent = countLeadingSpaces(line);
            if (idx == 0 && trimmed.startsWith("-")) {
                if (trimmed.equals("-")) {
                    continue;
                }
                keyPart = trimmed.substring(1).trim();
                expectedKeyIndent = line.indexOf(keyPart);
            } else {
                if (expectedKeyIndent < 0) {
                    expectedKeyIndent = lineIndent;
                }
                if (lineIndent != expectedKeyIndent && lineIndent != baseIndent + 2) {
                    continue;
                }
            }
            String val = matchKeyValueLine(keyPart, fieldKey);
            if (val != null) {
                return val;
            }
        }
        return null;
    }

    private static String extractFromFlowMapping(String s, String targetKey) {
        int len = s.length();
        int i = 0;
        if (i < len && s.charAt(i) == '{') i++;
        int depth = 1;

        while (i < len && depth > 0) {
            i = skipWsAndCommas(s, i);
            if (i >= len || s.charAt(i) == '}') break;

            // Parse key (unquoted, single-quoted, or double-quoted)
            int[] nextPos = new int[1];
            String key = parseYamlToken(s, i, true, nextPos);
            i = nextPos[0];
            while (i < len && s.charAt(i) == ' ') i++;
            if (i >= len || s.charAt(i) != ':') {
                // Advance to next comma at depth 1
                i = skipFlowValue(s, i);
                continue;
            }
            i++; // skip ':'
            while (i < len && s.charAt(i) == ' ') i++;

            if (targetKey.equals(key)) {
                return parseYamlToken(s, i, false, nextPos);
            }
            i = skipFlowValue(s, i);
        }
        return null;
    }

    private static int skipWsAndCommas(String s, int i) {
        while (i < s.length()) {
            char c = s.charAt(i);
            if (c == ' ' || c == '\t' || c == ',') i++;
            else break;
        }
        return i;
    }

    private static int skipFlowValue(String s, int i) {
        int len = s.length();
        int nested = 0;
        while (i < len) {
            char c = s.charAt(i);
            if (c == '"') {
                i++;
                while (i < len) {
                    if (s.charAt(i) == '\\' && i + 1 < len) { i += 2; continue; }
                    if (s.charAt(i) == '"') { i++; break; }
                    i++;
                }
                continue;
            }
            if (c == '\'') {
                i++;
                while (i < len) {
                    if (s.charAt(i) == '\'') {
                        if (i + 1 < len && s.charAt(i + 1) == '\'') { i += 2; continue; }
                        i++;
                        break;
                    }
                    i++;
                }
                continue;
            }
            if (c == '{' || c == '[') { nested++; i++; continue; }
            if (c == '}' || c == ']') {
                if (nested == 0) break;
                nested--;
                i++;
                continue;
            }
            if (c == ',' && nested == 0) { i++; break; }
            i++;
        }
        return i;
    }

    private static String matchKeyValueLine(String line, String targetKey) {
        int[] nextPos = new int[1];
        String key = parseYamlToken(line, 0, true, nextPos);
        if (!targetKey.equals(key)) {
            return null;
        }
        int i = nextPos[0];
        while (i < line.length() && line.charAt(i) == ' ') i++;
        if (i >= line.length() || line.charAt(i) != ':') {
            return null;
        }
        i++;
        while (i < line.length() && line.charAt(i) == ' ') i++;
        if (i >= line.length()) {
            return "";
        }
        return parseBlockScalarValue(line, i);
    }

    private static String parseYamlToken(String s, int start, boolean isKey, int[] endOut) {
        int len = s.length();
        int i = start;
        if (i >= len) {
            endOut[0] = i;
            return "";
        }
        char first = s.charAt(i);
        if (first == '"') {
            return parseDoubleQuoted(s, i, endOut);
        }
        if (first == '\'') {
            return parseSingleQuoted(s, i, endOut);
        }
        StringBuilder sb = new StringBuilder();
        while (i < len) {
            char c = s.charAt(i);
            if (isKey && c == ':') break;
            if (!isKey && (c == ',' || c == '}' || c == ']')) break;
            if (!isKey && c == '#' && i > start && s.charAt(i - 1) == ' ') break;
            sb.append(c);
            i++;
        }
        endOut[0] = i;
        return sb.toString().trim();
    }

    private static String parseBlockScalarValue(String line, int start) {
        int[] endOut = new int[1];
        char first = line.charAt(start);
        if (first == '"') {
            return parseDoubleQuoted(line, start, endOut);
        }
        if (first == '\'') {
            return parseSingleQuoted(line, start, endOut);
        }
        // Unquoted block scalar: '#' starts comment ONLY when preceded by whitespace
        int end = line.length();
        for (int i = start + 1; i < line.length(); i++) {
            if (line.charAt(i) == '#' && Character.isWhitespace(line.charAt(i - 1))) {
                end = i;
                break;
            }
        }
        return line.substring(start, end).trim();
    }

    private static String parseSingleQuoted(String s, int start, int[] endOut) {
        StringBuilder sb = new StringBuilder();
        int i = start + 1;
        int len = s.length();
        while (i < len) {
            char c = s.charAt(i);
            if (c == '\'') {
                if (i + 1 < len && s.charAt(i + 1) == '\'') {
                    sb.append('\'');
                    i += 2;
                    continue;
                }
                i++;
                break;
            }
            sb.append(c);
            i++;
        }
        endOut[0] = i;
        return sb.toString();
    }

    private static String parseDoubleQuoted(String s, int start, int[] endOut) {
        StringBuilder sb = new StringBuilder();
        int i = start + 1;
        int len = s.length();
        while (i < len) {
            char c = s.charAt(i);
            if (c == '"') {
                i++;
                break;
            }
            if (c == '\\' && i + 1 < len) {
                char esc = s.charAt(i + 1);
                switch (esc) {
                    case '"': sb.append('"'); i += 2; break;
                    case '\\': sb.append('\\'); i += 2; break;
                    case '/': sb.append('/'); i += 2; break;
                    case 'n': sb.append('\n'); i += 2; break;
                    case 'r': sb.append('\r'); i += 2; break;
                    case 't': sb.append('\t'); i += 2; break;
                    case 'x':
                        if (i + 4 <= len) {
                            try {
                                int cp = Integer.parseInt(s.substring(i + 2, i + 4), 16);
                                sb.append((char) cp);
                                i += 4;
                                break;
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        sb.append(esc);
                        i += 2;
                        break;
                    case 'u':
                        if (i + 6 <= len) {
                            try {
                                int cp = Integer.parseInt(s.substring(i + 2, i + 6), 16);
                                sb.append((char) cp);
                                i += 6;
                                break;
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        sb.append(esc);
                        i += 2;
                        break;
                    case 'U':
                        if (i + 10 <= len) {
                            try {
                                int cp = Integer.parseInt(s.substring(i + 2, i + 10), 16);
                                if (Character.isValidCodePoint(cp)) {
                                    sb.appendCodePoint(cp);
                                    i += 10;
                                    break;
                                }
                            } catch (NumberFormatException ignored) {
                            }
                        }
                        sb.append(esc);
                        i += 2;
                        break;
                    default:
                        sb.append(esc);
                        i += 2;
                        break;
                }
                continue;
            }
            sb.append(c);
            i++;
        }
        endOut[0] = i;
        return sb.toString();
    }

    private static boolean isInfoBanner(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        for (String kw : INFO_KEYWORDS) {
            if (low.contains(kw)) {
                return true;
            }
        }
        return false;
    }

    private static List<String> sortStreamingPriority(List<String> names) {
        Collections.sort(names, (a, b) -> Integer.compare(regionScore(a), regionScore(b)));
        return names;
    }

    private static int regionScore(String name) {
        String low = name.toLowerCase(Locale.ROOT);
        if (low.contains("新加坡") || low.contains("狮城") || low.contains("singapore") || WORD_SG.matcher(low).find()) return 0;
        if (low.contains("台湾") || low.contains("台北") || low.contains("taiwan") || WORD_TW.matcher(low).find()) return 1;
        if (low.contains("香港") || low.contains("hong kong") || WORD_HK.matcher(low).find()) return 2;
        if (low.contains("日本") || low.contains("东京") || low.contains("大阪") || low.contains("japan") || WORD_JP.matcher(low).find()) return 3;
        if (low.contains("美国") || low.contains("洛杉矶") || low.contains("圣何塞") || low.contains("united states") || WORD_US.matcher(low).find()) return 4;
        return 5;
    }

    private static int countLeadingSpaces(String line) {
        int i = 0;
        while (i < line.length() && line.charAt(i) == ' ') {
            i++;
        }
        return i;
    }

    public static String yamlDoubleQuote(String s) {
        StringBuilder sb = new StringBuilder(s.length() + 4);
        sb.append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\': sb.append("\\\\"); break;
                case '"': sb.append("\\\""); break;
                case '\n': sb.append("\\n"); break;
                case '\r': sb.append("\\r"); break;
                case '\t': sb.append("\\t"); break;
                default: sb.append(c); break;
            }
        }
        sb.append('"');
        return sb.toString();
    }
}
