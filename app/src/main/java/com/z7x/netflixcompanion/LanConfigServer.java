package com.z7x.netflixcompanion;

import android.content.Context;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Ephemeral, single-use-token-authenticated LAN HTTP server for zero-ADB phone QR onboarding.
 *
 * Security & resource safeguards:
 * - Requires a real LAN IPv4 (rejects 127.x loopback and 169.254.x link-local addresses).
 * - Bounded worker pool (max 4 concurrent connections via Semaphore) + active socket tracking.
 * - Single in-flight import guard + session invalidation immediately after first successful import
 *   or dialog close, preventing stale in-flight requests from overwriting newer configs.
 * - Validates converted config with `libmihomo.so -t` before replacing active mihomo.yaml.
 */
public final class LanConfigServer {
    private static final String TAG = "NetflixTvLanSrv";
    private static final int PORT_START = 18790;
    private static final int PORT_END = 18797;
    private static final int MAX_BODY_BYTES = 2 * 1024 * 1024;
    private static final int MAX_HEADER_BYTES = 16 * 1024;
    private static final int MAX_CONCURRENT_CONNS = 4;

    public interface ImportListener {
        void onConfigImported(int nodeCount);
        void onImportError(String errorMessage);
    }

    private final Context appContext;
    private final ImportListener listener;
    private final String sessionToken;
    private final Object lifecycleLock = new Object();
    private final Semaphore connPermits = new Semaphore(MAX_CONCURRENT_CONNS);
    private final AtomicBoolean importInFlight = new AtomicBoolean(false);
    private final Set<Socket> activeSockets = Collections.synchronizedSet(new HashSet<>());
    private final Set<HttpURLConnection> activeDownloads = Collections.synchronizedSet(new HashSet<>());
    private final Set<java.lang.Process> activeValidations = Collections.synchronizedSet(new HashSet<>());

    private volatile boolean running = false;
    private volatile boolean sessionConsumed = false;
    private volatile ServerSocket serverSocket;
    private ExecutorService workerPool;
    private Thread acceptThread;
    private String lanIp;
    private int boundPort = -1;

    public LanConfigServer(Context context, ImportListener listener) {
        this.appContext = context.getApplicationContext();
        this.listener = listener;
        this.sessionToken = generateToken();
    }

    public String start() throws IOException {
        synchronized (lifecycleLock) {
            if (running && serverSocket != null) {
                return buildUrl();
            }
            String detectedIp = detectLanIpv4();
            if (detectedIp == null) {
                throw new IOException("未检测到 Wi-Fi 局域网 IP，请先让电视连接局域网 Wi-Fi 后重试");
            }
            lanIp = detectedIp;
            serverSocket = bindAvailablePort();
            boundPort = serverSocket.getLocalPort();
            workerPool = Executors.newFixedThreadPool(MAX_CONCURRENT_CONNS);
            running = true;
            sessionConsumed = false;

            acceptThread = new Thread(this::acceptLoop, "tv-lan-cfg-srv");
            acceptThread.setDaemon(true);
            acceptThread.start();
            return buildUrl();
        }
    }

    public void stop() {
        // Flip cancellation flags & terminate in-flight downloads/validations IMMEDIATELY
        // without waiting on lifecycleLock so UI thread never stalls or ANRs on dialog close.
        running = false;
        sessionConsumed = true;
        synchronized (activeDownloads) {
            for (HttpURLConnection c : activeDownloads) {
                try {
                    c.disconnect();
                } catch (Throwable ignored) {
                }
            }
            activeDownloads.clear();
        }
        synchronized (activeValidations) {
            for (java.lang.Process p : activeValidations) {
                try {
                    p.destroyForcibly();
                } catch (Throwable ignored) {
                }
            }
            activeValidations.clear();
        }

        Thread toJoin;
        synchronized (lifecycleLock) {
            ServerSocket ss = serverSocket;
            serverSocket = null;
            if (ss != null) {
                try {
                    ss.close();
                } catch (IOException ignored) {
                }
            }
            synchronized (activeSockets) {
                for (Socket s : activeSockets) {
                    try {
                        s.close();
                    } catch (IOException ignored) {
                    }
                }
                activeSockets.clear();
            }
            if (workerPool != null) {
                workerPool.shutdownNow();
                workerPool = null;
            }
            toJoin = acceptThread;
            acceptThread = null;
            boundPort = -1;
        }
        if (toJoin != null && toJoin != Thread.currentThread()) {
            try {
                toJoin.join(300L);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
        }
    }

    public String buildUrl() {
        return "http://" + lanIp + ":" + boundPort + "/?t=" + sessionToken;
    }

    private ServerSocket bindAvailablePort() throws IOException {
        for (int p = PORT_START; p <= PORT_END; p++) {
            try {
                ServerSocket ss = new ServerSocket(p);
                ss.setReuseAddress(true);
                return ss;
            } catch (IOException ignored) {
            }
        }
        return new ServerSocket(0);
    }

    private void acceptLoop() {
        while (running) {
            ServerSocket ss = serverSocket;
            if (ss == null) {
                break;
            }
            try {
                Socket client = ss.accept();
                if (!running || !connPermits.tryAcquire()) {
                    try {
                        writeResponse(client.getOutputStream(), 503, "text/plain; charset=UTF-8", "Server Busy");
                    } catch (IOException ignored) {
                    }
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                    continue;
                }
                activeSockets.add(client);
                ExecutorService pool = workerPool;
                if (pool == null || pool.isShutdown()) {
                    activeSockets.remove(client);
                    connPermits.release();
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                    break;
                }
                try {
                    pool.execute(() -> {
                        try {
                            handleClient(client);
                        } finally {
                            activeSockets.remove(client);
                            connPermits.release();
                        }
                    });
                } catch (RejectedExecutionException rej) {
                    activeSockets.remove(client);
                    connPermits.release();
                    try {
                        client.close();
                    } catch (IOException ignored) {
                    }
                    if (!running) {
                        break;
                    }
                }
            } catch (IOException e) {
                if (running) {
                    Log.w(TAG, "Accept error", e);
                }
                break;
            }
        }
    }

    private void handleClient(Socket socket) {
        try (Socket s = socket) {
            s.setSoTimeout(10_000);
            BufferedInputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();

            String requestLine = readLineBounded(in, 2048);
            if (requestLine == null || requestLine.isEmpty()) {
                return;
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeResponse(out, 400, "text/plain; charset=UTF-8", "Bad Request");
                return;
            }
            String method = parts[0].toUpperCase(Locale.US);
            String fullTarget = parts[1];

            Map<String, String> headers = new HashMap<>();
            int headerBytes = requestLine.length();
            while (true) {
                String line = readLineBounded(in, 4096);
                if (line == null || line.isEmpty()) {
                    break;
                }
                headerBytes += line.length();
                if (headerBytes > MAX_HEADER_BYTES) {
                    writeResponse(out, 431, "text/plain; charset=UTF-8", "Headers Too Large");
                    return;
                }
                int colon = line.indexOf(':');
                if (colon > 0) {
                    String k = line.substring(0, colon).trim().toLowerCase(Locale.US);
                    String v = line.substring(colon + 1).trim();
                    headers.put(k, v);
                }
            }

            String path = fullTarget;
            String query = "";
            int qIdx = fullTarget.indexOf('?');
            if (qIdx >= 0) {
                path = fullTarget.substring(0, qIdx);
                query = fullTarget.substring(qIdx + 1);
            }

            String suppliedToken = extractQueryParam(query, "t");
            if (suppliedToken.isEmpty()) {
                suppliedToken = headers.getOrDefault("x-session-token", "");
            }
            if (!running || sessionConsumed || !isTokenValid(suppliedToken)) {
                writeResponse(out, 403, "text/plain; charset=UTF-8", "会话已失效，请在电视端重新打开二维码扫描。");
                return;
            }

            if ("GET".equals(method) && ("/".equals(path) || "/index.html".equals(path))) {
                writeResponse(out, 200, "text/html; charset=UTF-8", buildUploadHtml(sessionToken));
                return;
            }

            if ("POST".equals(method) && "/api/import".equals(path)) {
                if (!importInFlight.compareAndSet(false, true)) {
                    writeJson(out, 409, false, "正在处理上一次导入，请稍候...", 0);
                    return;
                }
                try {
                    handleImportPost(in, out, headers);
                } finally {
                    importInFlight.set(false);
                }
                return;
            }

            writeResponse(out, 404, "text/plain; charset=UTF-8", "Not Found");
        } catch (Exception e) {
            if (running) {
                Log.w(TAG, "Client request error", e);
            }
        }
    }

    private void handleImportPost(BufferedInputStream in, OutputStream out, Map<String, String> headers) throws IOException {
        int contentLength;
        try {
            contentLength = Integer.parseInt(headers.getOrDefault("content-length", "0"));
        } catch (NumberFormatException e) {
            writeJson(out, 400, false, "无效的 Content-Length", 0);
            return;
        }
        if (contentLength <= 0 || contentLength > MAX_BODY_BYTES) {
            writeJson(out, 413, false, "提交内容为空或超过 2MB 上限", 0);
            return;
        }

        byte[] bodyBytes = readExactBytes(in, contentLength);
        String bodyStr = new String(bodyBytes, StandardCharsets.UTF_8);

        ClashYamlConverter.CancelSignal cancelSignal = new ClashYamlConverter.CancelSignal() {
            @Override
            public boolean isCancelled() {
                return !running || sessionConsumed;
            }

            @Override
            public void registerConnection(HttpURLConnection conn) {
                activeDownloads.add(conn);
            }

            @Override
            public void unregisterConnection(HttpURLConnection conn) {
                activeDownloads.remove(conn);
            }
        };

        VpnConfigManager.ValidationCancel valCancel = new VpnConfigManager.ValidationCancel() {
            @Override
            public boolean isCancelled() {
                return !running || sessionConsumed;
            }

            @Override
            public void registerProcess(java.lang.Process proc) {
                activeValidations.add(proc);
            }

            @Override
            public void unregisterProcess(java.lang.Process proc) {
                activeValidations.remove(proc);
            }
        };

        File validatedCandidate = null;
        boolean committed = false;
        int importedNodeCount = 0;
        try {
            JSONObject req = new JSONObject(bodyStr);
            String mode = req.optString("mode", "yaml");
            String secret = VpnConfigManager.getOrCreateControllerSecret(appContext);
            ClashYamlConverter.ConvertResult res;
            if ("url".equals(mode)) {
                res = ClashYamlConverter.fetchAndConvertSubscription(req.optString("url", ""), secret, cancelSignal);
            } else {
                res = ClashYamlConverter.convertRawYaml(req.optString("yaml", ""), secret);
            }

            // Stage 1: Dry-run validate with libmihomo.so -t OUTSIDE lifecycleLock so stop()/UI never blocks
            validatedCandidate = VpnConfigManager.validateMihomoCandidate(appContext, res.minimalYaml, valCancel);

            // Stage 2: Acquire CONFIG_LOCK/.import.lock & stage backup OUTSIDE lifecycleLock;
            // only acquire lifecycleLock for the microsecond final commit gate so stop() never blocks on disk I/O.
            committed = VpnConfigManager.commitValidatedMihomoConfig(appContext, validatedCandidate, valCancel, () -> {
                synchronized (lifecycleLock) {
                    if (!running || sessionConsumed) {
                        return false;
                    }
                    sessionConsumed = true;
                    return true;
                }
            });
            if (!committed) {
                try {
                    writeJson(out, 403, false, "电视端已关闭二维码弹窗，导入已取消", 0);
                } catch (IOException ignored) {
                }
                return;
            }
            importedNodeCount = res.nodeCount;

            // Best-effort HTTP response to phone; a phone disconnect after commit MUST NOT skip VPN reload
            try {
                writeJson(out, 200, true, "校验通过！已导入 " + importedNodeCount + " 个节点，电视正在自动重启隧道。", importedNodeCount);
            } catch (IOException writeErr) {
                Log.w(TAG, "Config committed, but phone disconnected before receiving HTTP 200", writeErr);
            }
            if (listener != null) {
                listener.onConfigImported(importedNodeCount);
            }
        } catch (Exception e) {
            if (!committed) {
                String err = e.getMessage() != null ? e.getMessage() : "配置解析或校验失败";
                try {
                    writeJson(out, 400, false, err, 0);
                } catch (IOException ignored) {
                }
                if (listener != null && running) {
                    listener.onImportError(err);
                }
            }
        } finally {
            if (validatedCandidate != null && validatedCandidate.exists()) {
                //noinspection ResultOfMethodCallIgnored
                validatedCandidate.delete();
            }
        }
    }

    private boolean isTokenValid(String supplied) {
        if (supplied == null || supplied.length() != sessionToken.length()) {
            return false;
        }
        return MessageDigest.isEqual(
                supplied.getBytes(StandardCharsets.US_ASCII),
                sessionToken.getBytes(StandardCharsets.US_ASCII)
        );
    }

    private static String extractQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) {
            return "";
        }
        String prefix = key + "=";
        for (String part : query.split("&")) {
            if (part.startsWith(prefix)) {
                return part.substring(prefix.length());
            }
        }
        return "";
    }

    private static String readLineBounded(InputStream in, int maxLen) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(128);
        int b;
        int count = 0;
        while ((b = in.read()) != -1) {
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                baos.write(b);
                if (++count > maxLen) {
                    throw new IOException("Line too long");
                }
            }
        }
        if (b == -1 && baos.size() == 0) {
            return null;
        }
        return new String(baos.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readExactBytes(InputStream in, int len) throws IOException {
        byte[] buf = new byte[len];
        int offset = 0;
        while (offset < len) {
            int n = in.read(buf, offset, len - offset);
            if (n < 0) {
                throw new IOException("Unexpected EOF while reading body");
            }
            offset += n;
        }
        return buf;
    }

    private static void writeJson(OutputStream out, int status, boolean ok, String msg, int count) throws IOException {
        try {
            JSONObject obj = new JSONObject();
            obj.put("ok", ok);
            obj.put("message", msg);
            obj.put("count", count);
            writeResponse(out, status, "application/json; charset=UTF-8", obj.toString());
        } catch (Exception ignored) {
            writeResponse(out, status, "application/json; charset=UTF-8", "{\"ok\":false,\"message\":\"json error\"}");
        }
    }

    private static void writeResponse(OutputStream out, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        String reason = status == 200 ? "OK" : (status == 400 ? "Bad Request" : (status == 403 ? "Forbidden" : "Error"));
        String header = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes(StandardCharsets.US_ASCII));
        out.write(bytes);
        out.flush();
    }

    private static String generateToken() {
        byte[] raw = new byte[6];
        new SecureRandom().nextBytes(raw);
        StringBuilder sb = new StringBuilder(12);
        for (byte b : raw) {
            sb.append(String.format(Locale.US, "%02x", b & 0xFF));
        }
        return sb.toString();
    }

    /**
     * Detects a reachable LAN IPv4 address (preferring wlan/eth); returns null if only
     * loopback (127.x) or link-local (169.254.x) interfaces exist.
     */
    public static String detectLanIpv4() {
        String fallback = null;
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces == null) {
                return null;
            }
            for (NetworkInterface nif : Collections.list(ifaces)) {
                if (!nif.isUp() || nif.isLoopback()) {
                    continue;
                }
                String name = nif.getName().toLowerCase(Locale.US);
                if (name.startsWith("tun") || name.startsWith("ppp") || name.startsWith("dummy")) {
                    continue;
                }
                for (InetAddress addr : Collections.list(nif.getInetAddresses())) {
                    if (addr instanceof Inet4Address && !addr.isLoopbackAddress() && !addr.isLinkLocalAddress()) {
                        String ip = addr.getHostAddress();
                        if (ip == null || ip.startsWith("127.") || ip.startsWith("169.254.") || ip.startsWith("10.233.233.")) {
                            continue;
                        }
                        if (name.startsWith("wlan") || name.startsWith("eth")) {
                            return ip;
                        }
                        fallback = ip;
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return fallback;
    }

    private static String buildUploadHtml(String token) {
        return "<!doctype html><html lang='zh-CN'><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>Netflix TV 伴侣 — 节点配置导入</title>"
                + "<style>"
                + "body{margin:0;padding:20px;background:#0f1117;color:#f1f5f9;font-family:-apple-system,BlinkMacSystemFont,sans-serif}"
                + ".card{max-width:560px;margin:0 auto;background:#181c26;border:1px solid #2b3244;border-radius:14px;padding:20px}"
                + "h1{margin:0 0 8px;font-size:20px;color:#e50914}p.sub{margin:0 0 18px;font-size:13px;color:#94a3b8;line-height:1.5}"
                + ".tabs{display:flex;gap:8px;margin-bottom:14px}"
                + ".tab{flex:1;padding:10px;border-radius:10px;border:1px solid #334155;background:#1e2433;color:#cbd5e1;font-weight:700;cursor:pointer}"
                + ".tab.active{background:#e50914;border-color:#e50914;color:#fff}"
                + "label{display:block;font-size:13px;color:#cbd5e1;margin:8px 0 6px;font-weight:600}"
                + "input[type=url],input[type=file],textarea{width:100%;box-sizing:border-box;background:#0d1017;color:#fff;border:1px solid #334155;border-radius:10px;padding:12px;font-size:14px}"
                + "textarea{min-height:170px;font-family:monospace;font-size:12px}"
                + "button.submit{width:100%;margin-top:14px;padding:14px;border:none;border-radius:10px;background:#e50914;color:#fff;font-size:16px;font-weight:700;cursor:pointer}"
                + "button.submit:disabled{opacity:.55}"
                + ".msg{margin-top:14px;padding:12px;border-radius:10px;font-size:14px;display:none}"
                + ".msg.ok{display:block;background:#133322;border:1px solid #22c55e;color:#86efac}"
                + ".msg.err{display:block;background:#3a161a;border:1px solid #ef4444;color:#fca5a5}"
                + "</style></head><body><div class='card'>"
                + "<h1>Netflix TV 伴侣 — 导入节点</h1>"
                + "<p class='sub'>请在可信家庭 Wi-Fi 局域网内使用。一次性令牌在成功导入或关闭电视弹窗后立即作废；配置会在 TV 端通过 Mihomo 核心预校验，校验不通过绝不覆盖原配置。</p>"
                + "<div class='tabs'>"
                + "<button id='tUrl' class='tab active' onclick='switchTab(\"url\")'>方式一：粘贴 Clash 订阅链接</button>"
                + "<button id='tYaml' class='tab' onclick='switchTab(\"yaml\")'>方式二：上传 / 粘贴 YAML</button>"
                + "</div>"
                + "<div id='paneUrl'>"
                + "<label>Clash / Mihomo 专用订阅链接（非通用 Base64 链接）</label>"
                + "<input id='subUrl' type='url' placeholder='https://example.com/clash/subscription...'>"
                + "</div>"
                + "<div id='paneYaml' style='display:none'>"
                + "<label>选择手机里的 Clash YAML 文件（可选）</label>"
                + "<input id='yamlFile' type='file' accept='.yaml,.yml,.txt' onchange='loadFile(this)'>"
                + "<label>或直接粘贴 Clash YAML 配置内容</label>"
                + "<textarea id='yamlText' placeholder='proxies:\n  - {name: ..., type: vless, server: ..., port: 443}'></textarea>"
                + "</div>"
                + "<button id='btnGo' class='submit' onclick='sendConfig()'>校验并推送到电视</button>"
                + "<div id='status' class='msg'></div>"
                + "</div><script>"
                + "const TOKEN='" + token + "';let mode='url';"
                + "try{if(window.history&&window.history.replaceState){window.history.replaceState({},'','/');}}catch(e){}"
                + "function switchTab(m){mode=m;document.getElementById('paneUrl').style.display=m==='url'?'block':'none';"
                + "document.getElementById('paneYaml').style.display=m==='yaml'?'block':'none';"
                + "document.getElementById('tUrl').className='tab'+(m==='url'?' active':'');"
                + "document.getElementById('tYaml').className='tab'+(m==='yaml'?' active':'');}"
                + "function loadFile(inp){const f=inp.files&&inp.files[0];if(!f)return;const r=new FileReader();"
                + "r.onload=()=>{document.getElementById('yamlText').value=r.result||'';};r.readAsText(f,'UTF-8');}"
                + "async function sendConfig(){const btn=document.getElementById('btnGo');const st=document.getElementById('status');"
                + "st.className='msg';btn.disabled=true;btn.textContent='正在校验并推送到电视...';"
                + "try{const body=mode==='url'?{mode:'url',url:document.getElementById('subUrl').value.trim()}:"
                + "{mode:'yaml',yaml:document.getElementById('yamlText').value};"
                + "const resp=await fetch('/api/import',{method:'POST',headers:{'Content-Type':'application/json','X-Session-Token':TOKEN},body:JSON.stringify(body)});"
                + "const data=await resp.json();st.className='msg '+(data.ok?'ok':'err');st.textContent=data.message||(data.ok?'导入成功':'导入失败');"
                + "}catch(e){st.className='msg err';st.textContent='网络请求失败：'+e;}finally{btn.disabled=false;btn.textContent='校验并推送到电视';}}"
                + "</script></body></html>";
    }
}
