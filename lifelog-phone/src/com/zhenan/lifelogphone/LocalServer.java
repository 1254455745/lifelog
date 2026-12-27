package com.zhenan.lifelogphone;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.URL;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 手机端内嵌的局域网接收服务，接口与 Mac 端 server.py 保持一致：
 *   PUT    /upload                 手表上传录音分段 / loc.jsonl
 *   POST   /api/watch?after=<id>   手表上报状态并轮询远程指令
 *   POST   /api/phone/cmd?cmd=     手机页面下发指令 start / stop / sync
 *   GET    /api/phone/state        手机页面轮询的状态
 *   GET    /                       控制台网页（assets/ui.html）
 *   GET    /audio/<name>           录音流（支持 Range，用于播放 / 下载）
 *   DELETE /api/audio/<name>       删除某段录音
 *   GET    /phone.apk              本 App 安装包
 * 纯 java.net + org.json，无第三方依赖。
 */
public class LocalServer {

    public interface Log { void log(String s); }
    public interface UpdateHandler {
        JSONObject checkUpdate();
        JSONObject installUpdate();
    }

    private static final Pattern REC_NAME = Pattern.compile("rec_(\\d{4})(\\d{2})(\\d{2})_(\\d{2})(\\d{2})(\\d{2})\\.m4a");
    private static final String MAC = PhoneServerService.MAC;
    private final LocalWave localWave = new LocalWave();
    private final DayIndex index = new DayIndex(f -> {
        android.media.MediaMetadataRetriever r = new android.media.MediaMetadataRetriever();
        try {
            r.setDataSource(f.getAbsolutePath());
            String ms = r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            return Long.parseLong(ms) / 1000.0;
        } finally { r.release(); }
    });

    private final File dataDir, audioDir, locFile, cmdsFile, statusFile;
    private final byte[] uiHtml;
    private final File apkFile;
    private final int port;
    private final Object lock = new Object();
    private final Set<String> seenLoc = new HashSet<>();
    private final List<JSONObject> cmds = new ArrayList<>();
    private long nextId = 1;
    private JSONObject watch = new JSONObject();
    private double lastSeen = 0;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile boolean running = false;
    private ServerSocket serverSocket;
    private Thread acceptThread;
    private Log log = s -> { };
    private UpdateHandler updater;
    public volatile boolean peerDirty = false;   // 本机录音有变化，提醒服务尽快向 Mac 重新报到
    public volatile boolean needPushToMac = false; // 蓝牙收到新的手表数据，回到家里 Wi‑Fi 后自动补传到 Mac
    // 只有蓝牙会话中收到有效的 poll 才能点亮蓝牙状态。HTTP 和 Mac 的状态分别计时。
    private long lastBtSeen, lastLanSeen, lastBtTick;
    private Object btSession;
    private volatile boolean btListening, btDialing;
    private volatile String btStatus = "", btReason = "starting";
    private volatile int btProgress = -1;
    private volatile long lastBtAudio;
    private volatile boolean btWasIncoming;
    private volatile String btFileError = "";
    private final File locOffFile;               // 已上传到 Mac 的 loc.jsonl 字节数（增量上传用）
    private long locSent = 0;
    private volatile boolean locDirty = false;   // 手机补记了定位点，等连上 Mac 就传过去
    private volatile boolean locUploading = false;
    private long lastPhoneLocAt = 0;
    private volatile long recHintAt = 0;         // 从任一来源得知“手表正在录音”的时间

    public LocalServer(File dataDir, byte[] uiHtml, File apkFile, int port) {
        this.dataDir = dataDir;
        this.audioDir = new File(dataDir, "audio");
        this.locFile = new File(dataDir, "loc.jsonl");
        this.locOffFile = new File(dataDir, "loc_off.txt");
        this.cmdsFile = new File(dataDir, "cmds.json");
        this.statusFile = new File(dataDir, "watch_status.json");
        this.uiHtml = uiHtml;
        this.apkFile = apkFile;
        this.port = port;
        audioDir.mkdirs();
        dataDir.mkdirs();
        load();
    }

    public void setLog(Log l) { if (l != null) log = l; }
    public void setUpdateHandler(UpdateHandler u) { updater = u; }

    private void load() {
        if (locFile.exists()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(locFile), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) seenLoc.add(line.trim());
            } catch (Exception ignored) { }
        }
        try {
            if (locOffFile.exists()) {
                locSent = Long.parseLong(readText(locOffFile).trim());
                if (locSent < 0 || locSent > locFile.length()) locSent = 0;
            }
        } catch (Exception e) { locSent = 0; }
        if (cmdsFile.exists()) {
            try {
                JSONArray arr = new JSONArray(readText(cmdsFile));
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject c = arr.getJSONObject(i);
                    cmds.add(c);
                    nextId = Math.max(nextId, c.optLong("id") + 1);
                }
            } catch (Exception ignored) { }
        }
        if (statusFile.exists()) {
            try { watch = new JSONObject(readText(statusFile)); } catch (Exception ignored) { }
        }
    }

    public int getPort() { return port; }

    public void start() throws IOException {
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new java.net.InetSocketAddress("0.0.0.0", port));
        serverSocket = ss;
        running = true;
        acceptThread = new Thread(() -> {
            while (running) {
                try {
                    Socket s = ss.accept();
                    pool.execute(() -> handle(s));
                } catch (Exception e) {
                    if (running) log.log("accept err " + e);
                }
            }
        }, "lifelog-accept");
        acceptThread.start();
    }

    public void stop() {
        running = false;
        try { if (serverSocket != null) serverSocket.close(); } catch (Exception ignored) { }
        pool.shutdownNow();
    }

    // ---------- 连接处理 ----------

    private void handle(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(20000);
            InputStream in = new BufferedInputStream(s.getInputStream());
            OutputStream out = s.getOutputStream();
            String line = readLine(in);
            if (line == null || line.isEmpty()) return;
            String[] parts = line.split(" ");
            if (parts.length < 2) return;
            String method = parts[0];
            final boolean localPage = s.getInetAddress().isLoopbackAddress();
            String target = parts[1];
            String path = target, query = "";
            int qi = target.indexOf('?');
            if (qi >= 0) { path = target.substring(0, qi); query = target.substring(qi + 1); }
            Map<String, String> headers = new HashMap<>();
            String h;
            while ((h = readLine(in)) != null && !h.isEmpty()) {
                int i = h.indexOf(':');
                if (i > 0) headers.put(h.substring(0, i).trim().toLowerCase(Locale.US), h.substring(i + 1).trim());
            }
            long clen = 0;
            try { clen = Long.parseLong(headers.getOrDefault("content-length", "0")); } catch (Exception ignored) { }
            byte[] body = new byte[0];
            if (clen > 0) {
                if (clen > 64L * 1024 * 1024) { sendJson(out, 413, err("too big")); return; }
                body = readFully(in, (int) clen);
            }
            if ("GET".equals(method)) {
                if ("/".equals(path) || "/index.html".equals(path)) {
                    send(out, 200, "text/html; charset=utf-8", uiHtml, null);
                } else if ("/api/phone/state".equals(path)) {
                    sendJson(out, 200, todayState());
                } else if ("/status".equals(path)) {
                    sendJson(out, 200, statusJson());
                } else if ("/phone.apk".equals(path)) {
                    sendApk(out);
                } else if ("/api/day".equals(path)) {
                    handleDay(out, parseQuery(query).get("date"));
                } else if (localPage && "/api/mac-loclog".equals(path)) {
                    // 仅供手机自己的页面使用。只发送日期，不把本地坐标传给代理。
                    String date = parseQuery(query).get("date");
                    if (date == null || !date.matches("\\d{4}-\\d{2}-\\d{2}")) {
                        sendJson(out,400,err("无效日期")); return;
                    }
                    proxyToMac(out,"GET","/api/loclog?date=" + date,null,24000,"暂时无法读取 Mac 上的地点。");
                } else if ("/api/loclog".equals(path)) {
                    // 地点记录完全在手机本地聚合 + 直接用手机网络逆地理，无需连回家的 Mac
                    handleLocalLocLog(out, parseQuery(query).get("date"));
                } else if ("/api/reports".equals(path)) {
                    proxyToMac(out, "GET", "/api/reports", null, 12000, "连接家里的 Mac 后可查看活动日报。");
                } else if ("/api/report".equals(path)) {
                    proxyToMac(out, "GET", "/api/report?" + query, null, 20000, "连接家里的 Mac 后可查看活动日报。");
                } else if ("/api/summaries".equals(path)) {
                    proxyToMac(out, "GET", "/api/summaries", null, 8000, "连接 Mac 后可查看已存总结。");
                } else if ("/api/summary/full".equals(path)) {
                    proxyToMac(out, "GET", "/api/summary/full?" + query, null, 90000, "需要连接家里的 Mac 才能查看完整原文");
                } else if ("/api/summarize/progress".equals(path)) {
                    proxyToMac(out, "GET", "/api/summarize/progress", null, 15000);
                } else if ("/api/update/check".equals(path)) {
                    UpdateHandler u = updater;
                    sendJson(out, 200, u != null ? u.checkUpdate() : err("unsupported"));
                } else if (localPage && "/api/local-wave".equals(path)) {
                    String name = parseQuery(query).get("name");
                    if (name==null || !REC_NAME.matcher(name).matches()) {
                        sendJson(out,400,err("文件名无效"));return;
                    }
                    File file=new File(audioDir,name);
                    JSONObject wave=null;
                    if (file.isFile()) {
                        try { wave=localWave.get(file); }
                        catch(Exception ignored) { /* 不影响原声播放 */ }
                    }
                    sendJson(out,200,wave!=null?wave:err("暂时无法读取本地波形"));
                } else if ("/api/wave".equals(path)) {
                    proxyToMac(out, "GET", "/api/wave?" + query, null, 20000, "需要连接家里的 Mac 才能显示音波；不影响播放和拖动");
                } else if (localPage && ("/api/studio".equals(path) || "/api/transcript".equals(path))) {
                    proxyToMac(out, "GET", path + "?" + query, null, 120000, "请连接 Mac 所在的网络。手机上的录音仍可在录音库播放。");
                } else if (path.startsWith("/audio/")) {
                    String name = decode(path.substring(7));
                    if (localPage && REC_NAME.matcher(name).matches() && !new File(audioDir, name).isFile()) {
                        streamMacAudio(out, name, headers.get("range"));
                    } else {
                        handleAudio(out, name, headers.get("range"));
                    }
                } else {
                    sendJson(out, 404, err("not found"));
                }
            } else if ("POST".equals(method)) {
                Map<String, String> q = parseQuery(query);
                if (localPage && ("/api/voiceprint/enroll".equals(path) || "/api/voiceprint/reset".equals(path))) {
                    proxyToMac(out, "POST", path, body, 60000, "请连接 Mac 后再校准声纹");
                } else if ("/api/phone/cmd".equals(path)) {
                    handleCmd(out, q.get("cmd"));
                } else if ("/api/watch".equals(path)) {
                    handleWatch(out, q.get("after"), body);
                } else if ("/api/summarize/start".equals(path)) {
                    // 后台开始总结（长录音可能几十分钟），立即返回；页面再轮询 /api/summarize/progress
                    proxyToMac(out, "POST", "/api/summarize/start", body, 20000, "需要连接家里的 Mac 才能生成总结");
                } else if ("/api/summarize".equals(path)) {
                    proxyToMac(out, "POST", "/api/summarize", body, 900000);
                } else if ("/api/backfill".equals(path)) {
                    handleBackfill(out);
                } else if ("/api/push".equals(path)) {
                    handlePush(out);
                } else if ("/api/update/install".equals(path)) {
                    UpdateHandler u = updater;
                    sendJson(out, 200, u != null ? u.installUpdate() : err("unsupported"));
                } else {
                    sendJson(out, 404, err("not found"));
                }
            } else if ("PUT".equals(method)) {
                if ("/upload".equals(path)) {
                    handleUpload(out, headers.get("x-filename"), body);
                } else {
                    sendJson(out, 404, err("not found"));
                }
            } else if ("DELETE".equals(method)) {
                if (path.startsWith("/api/audio/")) {
                    handleDelete(out, decode(path.substring(11)));
                } else {
                    sendJson(out, 404, err("not found"));
                }
            } else {
                sendJson(out, 405, err("method"));
            }
        } catch (Exception e) {
            log.log("conn err " + e);
        }
    }

    // ---------- 接口实现 ----------

    private void handleCmd(OutputStream out, String cmd) throws IOException {
        if (cmd == null || !(cmd.equals("start") || cmd.equals("stop") || cmd.equals("sync"))) {
            sendJson(out, 400, err("bad cmd")); return;
        }
        JSONObject c = new JSONObject();
        long id;
        synchronized (lock) {
            id = nextId++;
            try { c.put("id", id); c.put("cmd", cmd); c.put("t", System.currentTimeMillis());
                c.put("token", java.util.UUID.randomUUID().toString()); } catch (Exception ignored) { }
            cmds.add(c);
            while (cmds.size() > 20) cmds.remove(0);
            saveCmdsLocked();
        }
        log.log("phone cmd queued " + id);
        JSONObject res = new JSONObject();
        try { res.put("ok", true); res.put("id", id); } catch (Exception ignored) { }
        sendJson(out, 200, res);
    }

    void noteBtState(boolean listening, String reason, String status) {
        btListening = listening;
        btStatus = status;
        btReason = reason;
    }
    void dialing(boolean now) { btDialing = now; }
    void progress(int percent) { btProgress = percent; }
    void releaseBluetooth(Object session) {
        synchronized (lock) {
            if (btSession == session) {
                btSession = null;
                btProgress = -1;
            }
        }
    }
    private boolean liveBluetooth() {
        return btSession != null && System.nanoTime() - lastBtTick < 12_000_000_000L;
    }

    boolean isCurrent(Object socket) {
        synchronized (lock) { return btSession == socket && liveBluetooth(); }
    }
    void transferError(String text) { btFileError = text; }
    JSONObject acceptBtWatch(JSONObject st, long after, Object session, boolean incoming) {
        return acceptWatch(st, after, session, incoming);
    }
    private JSONObject acceptWatch(JSONObject st, long after, Object session, boolean incoming) {
        JSONObject res = new JSONObject();
        try {
            JSONArray list = new JSONArray();
            long mx;
            synchronized (lock) {
                long now = System.currentTimeMillis();
                lastSeen = now / 1000.0;
                if (session != null) {
                    btSession = session;
                    lastBtSeen = now;
                    lastBtTick = System.nanoTime();
                    btWasIncoming = incoming;
                } else {
                    lastLanSeen = now;
                }
                st.put("ackId", (int) (nextId - 1));
                watch = st;
                saveStatusLocked();
                if (after >= 0) {
                    for (JSONObject c : cmds) {
                        long age = now - c.optLong("t");
                        if (c.optLong("id") > after && age >= 0 && age <= 30000) list.put(c);
                    }
                }
                mx = nextId - 1;
            }
            res.put("ok", true);
            res.put("cmds", list);
            res.put("max", mx);
            res.put("now", System.currentTimeMillis());
        } catch (Exception e) {
            res = err("bad");
        }
        return res;
    }

    private void handleWatch(OutputStream out, String afterStr, byte[] body) throws IOException {
        long after = 0;
        try { after = Long.parseLong(afterStr == null ? "0" : afterStr); } catch (Exception ignored) { }
        JSONObject res;
        try {
            JSONObject st = body.length > 0 ? new JSONObject(new String(body, StandardCharsets.UTF_8)) : new JSONObject();
            res = acceptWatch(st, after, null, false);
        } catch (Exception e) {
            res = err("bad");
        }
        sendJson(out, 200, res);
    }

    private JSONObject statusJson() throws IOException {
        JSONObject res = new JSONObject();
        try {
            List<String> names = listAudioNames();
            JSONArray latest = new JSONArray();
            for (int i = Math.max(0, names.size() - 3); i < names.size(); i++) latest.put(names.get(i));
            int locLines = 0;
            if (locFile.exists()) {
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(locFile), StandardCharsets.UTF_8))) {
                    while (br.readLine() != null) locLines++;
                }
            }
            res.put("ok", true); res.put("app", "lifelog"); res.put("audio_files", names.size()); res.put("latest", latest); res.put("loc_lines", locLines); res.put("port", port);
        } catch (Exception ignored) { }
        return res;
    }

    // 缓存 Mac 上已有的录音名单（用于标注“这段电脑上有没有”）
    private volatile Set<String> macNames = new HashSet<>();
    private volatile long macNamesAt = 0, macTryAt = 0;

    private void ensureMacList() {
        long now = System.currentTimeMillis();
        if (now - macNamesAt < 30_000L || now - macTryAt < 15_000L) return;
        macTryAt = now;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MAC + "/api/export/list").openConnection();
            c.setConnectTimeout(1500); c.setReadTimeout(2500);
            if (c.getResponseCode() != 200) return;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192]; int r; while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            }
            JSONObject o = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
            JSONArray arr = o.optJSONArray("segs");
            Set<String> names = new HashSet<>();
            if (arr != null) for (int i = 0; i < arr.length(); i++) {
                try { names.add(arr.getJSONObject(i).optString("name", "")); } catch (Exception ignored) { }
            }
            macNames = names;
            macNamesAt = now;
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private void handleDay(OutputStream out, String date) throws IOException {
        if (date == null || !date.matches("\\d{4}-\\d{2}-\\d{2}")) {
            sendJson(out,400,err("无效日期"));return;
        }
        JSONObject mac = null;
        if (System.currentTimeMillis() >= macStateFailUntil) {
            HttpURLConnection c = null;
            try {
                c = (HttpURLConnection)new URL(MAC + "/api/day?date=" + date).openConnection();
                c.setConnectTimeout(1100);c.setReadTimeout(8000);
                if (c.getResponseCode()==200) {
                    try (InputStream in=c.getInputStream();ByteArrayOutputStream body=new ByteArrayOutputStream()) {
                        byte[] buf=new byte[16384];int n;
                        while ((n=in.read(buf))>0) body.write(buf,0,n);
                        mac=new JSONObject(new String(body.toByteArray(),StandardCharsets.UTF_8));
                    }
                }
            } catch(Exception ignored) { }
            finally { if(c!=null)c.disconnect(); }
        }
        try { sendJson(out,200,index.forDate(date,audioDir,locFile,listAudioNames(),mac)); }
        catch(Exception e) { sendJson(out,400,err("无法读取这一天的录音")); }
    }

    private JSONObject todayState() throws IOException {
        JSONObject res = new JSONObject();
        try {
            long nowMs = System.currentTimeMillis();
            JSONObject ms = fetchMacState();
            res.put("macOnline", ms != null);
            if (ms != null) ensureMacList();
            // /api/phone/state 先于完整名单更新时，用状态中的文件名补齐最近的录音。
            Set<String> onMac = new HashSet<>();
            boolean hasIndex = ms != null && macNamesAt > 0 && nowMs - macNamesAt < 60_000L;
            if (hasIndex) onMac.addAll(macNames);
            JSONArray fromMac = ms == null ? null : ms.optJSONArray("segs");
            if (fromMac != null) for (int i=0;i<fromMac.length();i++) {
                JSONObject x = fromMac.optJSONObject(i);
                if (x!=null && REC_NAME.matcher(x.optString("name")).matches()) onMac.add(x.optString("name"));
            }
            String today = new SimpleDateFormat("yyyyMMdd", Locale.US).format(new Date());
            JSONArray segs = new JSONArray();
            JSONObject days = new JSONObject();
            List<String> localAudio = listAudioNames();
            int todayCount = 0, todaySec = 0;
            for (String n : localAudio) {
                String day = DayIndex.dateOf(n);
                days.put(day,days.optInt(day)+1);
                if (segs.length() >= 300 && !n.startsWith("rec_" + today + "_")) continue;
                long ts = parseRec(n);
                if (ts <= 0) continue;
                File f = new File(audioDir, n);
                long size = f.length();
                int dur = (int) (size * 8 / 32000);
                boolean isToday = n.startsWith("rec_" + today + "_");
                if (isToday) { todayCount++; todaySec += dur; }
                if (segs.length() < 300) {
                    JSONObject o = new JSONObject();
                    o.put("name", n); o.put("ts", ts); o.put("dur", dur); o.put("size", size); o.put("today", isToday);
                    o.put("has_phone", true);
                    o.put("has_mac", onMac.contains(n));
                    segs.put(o);
                }
            }
            JSONArray pts = new JSONArray();
            JSONObject lastLoc = null;
            int locCount = 0;
            if (locFile.exists()) {
                SimpleDateFormat ymd = new SimpleDateFormat("yyyyMMdd", Locale.US);
                try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(locFile), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = br.readLine()) != null) {
                        try {
                            JSONObject o = new JSONObject(line);
                            String src = o.optString("src");
                            if ("hb".equals(src) || "ev".equals(src)) continue;
                            long t = o.optLong("t");
                            if (!today.equals(ymd.format(new Date(t)))) continue;
                            locCount++;
                            JSONArray p = new JSONArray();
                            p.put(t); p.put(o.optDouble("lat", 0)); p.put(o.optDouble("lon", 0)); p.put(o.optDouble("acc", 0));
                            p.put("phone".equals(o.optString("src")) ? 1 : 0);
                            pts.put(p);
                            lastLoc = o;
                        } catch (Exception ignored) { }
                    }
                }
            }
            JSONArray ptsTrim = new JSONArray();
            for (int i = Math.max(0, pts.length() - 2000); i < pts.length(); i++) ptsTrim.put(pts.get(i));
            JSONObject todayObj = new JSONObject();
            todayObj.put("seg_count", todayCount); todayObj.put("seconds", todaySec); todayObj.put("loc_points", locCount);
            todayObj.put("last_loc", lastLoc == null ? JSONObject.NULL : lastLoc);
            todayObj.put("points", ptsTrim);
            res.put("localLastPoint",lastLoc==null?0:lastLoc.optLong("t"));
            JSONObject w, bt = new JSONObject();
            double seen;
            boolean bluetoothOnline, lanOnline;
            synchronized (lock) {
                // 读取 Mac 可能耗时数秒，所以在发送结果前重新取一次设备状态。
                nowMs = System.currentTimeMillis();
                w = new JSONObject(watch.toString());
                seen = lastSeen;
                bluetoothOnline = liveBluetooth();
                long gap = Math.min(12000, Math.max(3000, w.optLong("pollGap", 3000)));
                lanOnline = lastLanSeen > 0 && nowMs >= lastLanSeen && nowMs - lastLanSeen < gap * 2.5 + 6000;
                bt.put("connected", bluetoothOnline);
                bt.put("lastSeen", lastBtSeen);
                bt.put("origin", !bluetoothOnline ? "" : btWasIncoming ? "watch" : "phone");
                bt.put("listening", btListening);
                bt.put("connecting", !bluetoothOnline && btDialing);
                bt.put("reason", bluetoothOnline ? "connected" : btDialing ? "dialing" : btReason);
                bt.put("status", bluetoothOnline ? "" : btStatus);
                bt.put("progress", bluetoothOnline ? btProgress : -1);
                bt.put("received", lastBtAudio);
                bt.put("fileError", btFileError);
            }
            boolean online = bluetoothOnline || lanOnline;
            res.put("ok", true); res.put("host", "phone"); res.put("now", nowMs); res.put("watch", w); res.put("online", online);
            res.put("transport", bluetoothOnline ? "bluetooth" : lanOnline ? "lan" : "");
            res.put("lastSeen", (long) (seen * 1000)); res.put("today", todayObj); res.put("segs", segs);
            res.put("peer", new JSONObject().put("ip", "phone").put("port", port));
            res.put("bt", bt);

            // 在家连 Wi-Fi 时：Mac 一直在实时接收手表状态，直接把 Mac 的最新状态合进来，
            // 这样一打开手机 App 立刻就能看到和手表一致的状态，不用等手表轮询到手机。
            res.put("audioDays", days);
            if (ms != null) {
                JSONObject combined = ms.optJSONObject("audioDays");
                JSONObject union = new JSONObject();
                Set<String> allNames = new HashSet<>(onMac);
                allNames.addAll(localAudio);
                for (String name : allNames) {
                    if (!REC_NAME.matcher(name).matches()) continue;
                    String day = DayIndex.dateOf(name);
                    union.put(day,union.optInt(day)+1);
                }
                // Mac 未提供完整名单时，只能确定至少有多少唯一文件，不能直接相加。
                if (combined != null) for (java.util.Iterator<String> it=combined.keys();it.hasNext();) {
                    String day=it.next();
                    union.put(day,Math.max(union.optInt(day),combined.optInt(day)));
                }
                res.put("audioDays",union);
                if (ms.has("offlineMap")) res.put("offlineMap", ms.get("offlineMap"));
                JSONObject mw = ms.optJSONObject("watch");
                long mSeen = ms.optLong("lastSeen", 0);
                boolean mOnline = ms.optBoolean("online", false) && mw != null;
                boolean useMac = !bluetoothOnline && mw != null && ((!online && mSeen > (long) (seen * 1000)) ||
                        (mOnline && (!online || mSeen >= (long) (seen * 1000))));
                if (useMac) {
                    res.put("watch", mw);
                    res.put("online", mOnline);
                    if (!online) res.put("transport", mOnline ? "mac" : "");
                    res.put("lastSeen", mSeen);
                }
                JSONObject remoteToday=ms.optJSONObject("today");
                if (remoteToday!=null && (remoteToday.optInt("seg_count")>0||remoteToday.optInt("loc_points")>0)) {
                    res.put("today",remoteToday);
                }
                JSONArray msegs = fromMac;
                if (msegs != null) {
                    Set<String> localNames = new java.util.LinkedHashSet<>(localAudio);
                    Set<String> macSet = new HashSet<>();
                    JSONArray outSegs = new JSONArray();
                    for (int i = 0; i < msegs.length(); i++) {
                        try {
                            JSONObject so = msegs.getJSONObject(i);
                            String nm = so.optString("name", "");
                            if (!REC_NAME.matcher(nm).matches()) continue;
                            macSet.add(nm);
                            so.put("has_phone", localNames.contains(nm));
                            so.put("has_mac", true);
                            outSegs.put(so);
                        } catch (Exception ignored) { }
                    }
                    // 手机上有、Mac 上还没有的段也列出来
                    for (String n : localNames) {
                        if (macSet.contains(n)) continue;
                        long ts = parseRec(n);
                        if (ts <= 0) continue;
                        File f = new File(audioDir, n);
                        JSONObject o = new JSONObject();
                        long size = f.length();
                        o.put("name", n); o.put("ts", ts); o.put("dur", (int) (size * 8 / 32000));
                        o.put("size", size); o.put("today", n.startsWith("rec_" + today + "_"));
                        o.put("has_phone", true); o.put("has_mac", onMac.contains(n));
                        if (outSegs.length() < 300) outSegs.put(o);
                    }
                    res.put("segs", outSegs);
                }
                res.put("host", "phone");
                if (ms.has("daemon")) res.put("daemon", ms.get("daemon"));
            }
            try {
                JSONObject rw = res.optJSONObject("watch");
                if (res.optBoolean("online", false) && rw != null && "recording".equals(rw.optString("state"))) {
                    recHintAt = System.currentTimeMillis();
                }
            } catch (Exception ignored) { }
        } catch (Exception ignored) { }
        return res;
    }

    /** 手表此刻是否在录音（本机直接收到手表轮询，或页面刚从 Mac 合并到录音状态都算）。 */
    public boolean isWatchRecordingNow() {
        long now = System.currentTimeMillis();
        if (now - recHintAt < 8000L) return true;
        synchronized (lock) {
            if (!"recording".equals(watch.optString("state"))) return false;
            return lastSeen > 0 && now - (long) (lastSeen * 1000) < 8000L;
        }
    }

    /** 记一个手机定位点到本机 loc.jsonl（src=phone），随后由 syncLocIfDirty 同步给 Mac。 */
    public void recordPhoneLocation(double lat, double lon, double acc, String prov, long fixT) {
        if (Double.isNaN(lat) || Double.isNaN(lon) || lat < -90 || lat > 90 || lon < -180 || lon > 180) return;
        long now = System.currentTimeMillis();
        synchronized (lock) {
            if (now - lastPhoneLocAt < 6000L) return;   // 多个 provider 同时回调时去重
            lastPhoneLocAt = now;
            try {
                JSONObject o = new JSONObject();
                o.put("t", now);
                o.put("fix_t", fixT);
                o.put("lat", Math.round(lat * 1e6) / 1e6);
                o.put("lon", Math.round(lon * 1e6) / 1e6);
                o.put("acc", Math.round(acc * 10) / 10.0);
                o.put("prov", prov == null ? "" : prov);
                o.put("src", "phone");
                String line = o.toString();
                if (seenLoc.contains(line)) return;
                seenLoc.add(line);
                try (FileOutputStream fos = new FileOutputStream(locFile, true)) {
                    fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    fos.flush();
                }
                locDirty = true;
                log.log("phone loc saved " + o.optDouble("lat") + "," + o.optDouble("lon") + " acc=" + o.optDouble("acc"));
            } catch (Exception e) {
                log.log("phone loc save failed " + e);
            }
        }
    }

    /** 把本机 loc.jsonl 新增的行传给 Mac（增量：从上次成功处接着发，Mac 按行去重）。 */
    public void syncLocIfDirty() {
        if (!locDirty || locUploading) return;
        locUploading = true;
        try {
            long from;
            byte[] data;
            synchronized (lock) {
                if (!locDirty || !locFile.isFile() || locFile.length() == 0) return;
                long len = locFile.length();
                if (locSent > len) locSent = 0;               // 文件被重写/清空
                if (len - locSent > 8 * 1024 * 1024) locSent = 0;   // 积压太多就整份重传
                from = locSent;
                data = readLocTail(from, 2 * 1024 * 1024);
            }
            if (data == null) { locDirty = false; return; }
            if (uploadToMac("loc.jsonl", data)) {
                synchronized (lock) {
                    locSent = from + data.length;
                    if (locSent >= locFile.length()) locDirty = false;
                    saveLocOff();
                }
            }
        } catch (Exception ignored) {
        } finally {
            locUploading = false;
        }
    }

    /** 读 loc.jsonl 从 from 字节起、最多 max 字节，裁到整行（半行留到下次）。没有新内容返回 null。 */
    private byte[] readLocTail(long from, int max) throws IOException {
        long len = locFile.length();
        if (len <= from) return null;
        int want = (int) Math.min(len - from, (long) max);
        byte[] buf = new byte[want];
        try (RandomAccessFile raf = new RandomAccessFile(locFile, "r")) {
            raf.seek(from);
            int n = 0;
            while (n < want) {
                int r = raf.read(buf, n, want - n);
                if (r < 0) break;
                n += r;
            }
            if (n < want) want = n;
            int take = want;
            if (from + want < len) {           // 没到文件尾：只发完整的行
                take = -1;
                for (int i = want - 1; i >= 0; i--) if (buf[i] == '\n') { take = i + 1; break; }
                if (take <= 0) return null;
            }
            return java.util.Arrays.copyOf(buf, take);
        }
    }

    private void saveLocOff() {
        try (FileOutputStream fos = new FileOutputStream(locOffFile)) {
            fos.write(Long.toString(locSent).getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) { }
    }

    private volatile long macStateFailUntil = 0;

    /** 取 Mac 端 /api/phone/state（快速失败并缓存失败 5 秒，避免不在家时拖慢页面）。 */
    private JSONObject fetchMacState() {
        long now = System.currentTimeMillis();
        if (now < macStateFailUntil) return null;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MAC + "/api/phone/state").openConnection();
            c.setConnectTimeout(700);
            c.setReadTimeout(1500);
            if (c.getResponseCode() != 200) { macStateFailUntil = now + 5000; return null; }
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[16384]; int r; while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            }
            JSONObject o = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
            return o.optBoolean("ok", false) ? o : null;
        } catch (Exception e) {
            macStateFailUntil = now + 5000;
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // ---------- 地点记录（本地聚合 + 逆地理编码，不依赖 Mac） ----------

    /** 把某天的定位点聚合成「几点到几点、在哪个地址」；与 Mac 端 /api/loclog 返回结构一致。 */
    private void handleLocalLocLog(OutputStream out, String date) throws IOException {
        if (date == null || date.isEmpty()) {
            date = new SimpleDateFormat("yyyy-MM-dd", Locale.US).format(new Date());
        }
        if (!date.matches("\\d{4}-\\d{2}-\\d{2}")) {
            sendJson(out, 400, err("日期格式不对"));
            return;
        }
        try {
            sendJson(out, 200, localLocLog(date));
        } catch (Exception e) {
            JSONObject o = new JSONObject();
            try { o.put("ok", false); o.put("err", String.valueOf(e.getMessage())); } catch (Exception ignored) { }
            sendJson(out, 200, o);
        }
    }

    private JSONObject localLocLog(String date) throws Exception {
        List<double[]> pts = new ArrayList<>();   // {t, lat, lon, isPhone(0/1)}
        if (locFile != null && locFile.exists()) {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(locFile), StandardCharsets.UTF_8))) {
                SimpleDateFormat ymd = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
                String line;
                while ((line = br.readLine()) != null) {
                    line = line.trim();
                    if (line.isEmpty()) continue;
                    try {
                        JSONObject o = new JSONObject(line);
                        String src = o.optString("src", "watch");
                        if ("hb".equals(src) || "ev".equals(src)) continue;
                        double t = o.optDouble("t", 0);
                        double lat = o.optDouble("lat", Double.NaN);
                        double lon = o.optDouble("lon", Double.NaN);
                        if (!(t > 0) || Double.isNaN(lat) || Double.isNaN(lon)) continue;
                        if (lat < -90 || lat > 90 || lon < -180 || lon > 180) continue;
                        Date d = new Date((long) t);
                        if (!ymd.format(d).equals(date)) continue;
                        pts.add(new double[]{t, lat, lon, "phone".equals(src) ? 1 : 0});
                    } catch (Exception ignored) { }
                }
            }
        }
        Collections.sort(pts, (a, b) -> Double.compare(a[0], b[0]));
        List<Cluster> clusters = new ArrayList<>();
        for (double[] p : pts) {
            if (!clusters.isEmpty()) {
                Cluster c = clusters.get(clusters.size() - 1);
                long gap = (long) p[0] - c.t1;
                double dist = haversineM(c.lat0, c.lon0, p[1], p[2]);
                if (gap <= 20 * 60 * 1000L && dist <= 800) {
                    c.t1 = (long) p[0];
                    c.n++;
                    c.sumLat += p[1]; c.sumLon += p[2];
                    if (p[3] > 0.5) c.phoneN++;
                    continue;
                }
            }
            Cluster c = new Cluster();
            c.t0 = c.t1 = (long) p[0];
            c.lat0 = p[1]; c.lon0 = p[2];
            c.sumLat = p[1]; c.sumLon = p[2];
            c.n = 1;
            c.phoneN = p[3] > 0.5 ? 1 : 0;
            clusters.add(c);
        }
        JSONArray entries = new JSONArray();
        int fetched = 0, pending = 0;
        for (int i = clusters.size() - 1; i >= 0; i--) {   // 最新的地点放最上面
            Cluster c = clusters.get(i);
            double lat = Math.round(c.sumLat / c.n * 1e6) / 1e6;
            double lon = Math.round(c.sumLon / c.n * 1e6) / 1e6;
            String key = String.format(Locale.US, "%.3f,%.3f", lat, lon);
            String[] geo;
            synchronized (geoCache) { geo = geoCache.get(key); }
            if (geo == null && fetched < 5) {
                fetched++;
                geo = geoLookup(lat, lon, key);
            }
            if (geo == null) {
                geo = new String[]{"", ""};
                pending++;
            }
            String src = c.phoneN == c.n ? "phone" : (c.phoneN == 0 ? "watch" : "mix");
            JSONObject e = new JSONObject();
            e.put("t0", c.t0); e.put("t1", c.t1); e.put("lat", lat); e.put("lon", lon);
            e.put("count", c.n); e.put("src", src);
            e.put("addr", geo[0]); e.put("detail", geo[1]);
            entries.put(e);
        }
        JSONObject res = new JSONObject();
        res.put("ok", true); res.put("date", date); res.put("entries", entries); res.put("pending", pending);
        return res;
    }

    private static class Cluster {
        long t0, t1;
        double lat0, lon0, sumLat, sumLon;
        int n, phoneN;
    }

    private static double haversineM(double lat1, double lon1, double lat2, double lon2) {
        double r = 6371000.0;
        double p1 = Math.toRadians(lat1), p2 = Math.toRadians(lat2);
        double dp = p2 - p1, dl = Math.toRadians(lon2 - lon1);
        double a = Math.sin(dp / 2) * Math.sin(dp / 2) + Math.cos(p1) * Math.cos(p2) * Math.sin(dl / 2) * Math.sin(dl / 2);
        return 2 * r * Math.asin(Math.min(1.0, Math.sqrt(a)));
    }

    private final Map<String, String[]> geoCache = new HashMap<>();

    /** 查地址：内存缓存高德结果，失败用 BigDataCloud；返回 null 表示暂时取不到。 */
    private String[] geoLookup(double lat, double lon, String key) {
        synchronized (geoCache) {
            String[] hit = geoCache.get(key);
            if (hit != null) return hit;
        }
        String[] r = fetchGeo(lat, lon);
        if (r != null && r[0] != null && !r[0].isEmpty()) {
            synchronized (geoCache) { geoCache.put(key, r); }
            return r;
        }
        return null;
    }

    /** WGS84 -> GCJ02（高德坐标），与 Mac 端和前端地图换算一致。 */
    private static double[] wgs2gcj(double lat, double lng) {
        if (!(73.66 < lng && lng < 135.05 && 3.86 < lat && lat < 53.55)) return new double[]{lat, lng};
        final double a = 6378245.0, ee = 0.00669342162296594323;
        double dlat = transformLat(lng - 105.0, lat - 35.0);
        double dlng = transformLng(lng - 105.0, lat - 35.0);
        double rad = lat / 180.0 * Math.PI;
        double m = 1 - ee * Math.sin(rad) * Math.sin(rad);
        double s = Math.sqrt(m);
        dlat = dlat * 180.0 / ((a * (1 - ee)) / (m * s) * Math.PI);
        dlng = dlng * 180.0 / (a / s * Math.cos(rad) * Math.PI);
        return new double[]{lat + dlat, lng + dlng};
    }
    private static double transformLat(double x, double y) {
        double r = -100 + 2 * x + 3 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * Math.sqrt(Math.abs(x));
        r += (20 * Math.sin(6 * x * Math.PI) + 20 * Math.sin(2 * x * Math.PI)) * 2 / 3;
        r += (20 * Math.sin(y * Math.PI) + 40 * Math.sin(y / 3 * Math.PI)) * 2 / 3;
        r += (160 * Math.sin(y / 12 * Math.PI) + 320 * Math.sin(y * Math.PI / 30)) * 2 / 3;
        return r;
    }
    private static double transformLng(double x, double y) {
        double r = 300 + x + 2 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * Math.sqrt(Math.abs(x));
        r += (20 * Math.sin(6 * x * Math.PI) + 20 * Math.sin(2 * x * Math.PI)) * 2 / 3;
        r += (20 * Math.sin(x * Math.PI) + 40 * Math.sin(x / 3 * Math.PI)) * 2 / 3;
        r += (150 * Math.sin(x / 12 * Math.PI) + 300 * Math.sin(x / 30 * Math.PI)) * 2 / 3;
        return r;
    }

    private String[] fetchGeo(double lat, double lon) {
        // 1) 高德网页接口（与 Mac 端一致，无需 key）
        HttpURLConnection c = null;
        try {
            double[] g = wgs2gcj(lat, lon);
            String url = String.format(Locale.US, "https://www.amap.com/service/regeo?longitude=%.6f&latitude=%.6f", g[1], g[0]);
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4000); c.setReadTimeout(4000);
            c.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 15)");
            c.setRequestProperty("Referer", "https://www.amap.com/");
            if (c.getResponseCode() == 200) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                }
                JSONObject d = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
                JSONObject data = d.optJSONObject("data");
                if ("1".equals(String.valueOf(d.opt("status"))) && data != null
                        && "true".equals(String.valueOf(data.opt("result")))) {
                    String prov = data.optString("province", "");
                    String city = data.optString("city", "");
                    String dist = data.optString("district", "");
                    String base = prov;
                    if (!city.isEmpty() && !city.equals(prov)) base += city;
                    if (!dist.isEmpty()) base += dist;
                    String pos = data.optString("pos", "").trim();
                    String first = pos.isEmpty() ? "" : pos.split(",")[0].trim();
                    if (first.startsWith("在")) first = first.substring(1);
                    String addr = base;
                    if (!first.isEmpty()) addr += " · " + first;
                    if (!addr.replace("·", "").trim().isEmpty()) return new String[]{addr, pos};
                }
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        // 2) 备用 BigDataCloud
        try {
            String url = String.format(Locale.US,
                    "https://api.bigdatacloud.net/data/reverse-geocode-client?latitude=%.6f&longitude=%.6f&localityLanguage=zh",
                    lat, lon);
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4000); c.setReadTimeout(4000);
            c.setRequestProperty("User-Agent", "LifeLog/1.0");
            if (c.getResponseCode() == 200) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[8192]; int n; while ((n = in.read(buf)) > 0) bo.write(buf, 0, n);
                }
                JSONObject d = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
                String prov = d.optString("principalSubdivision", "").replace('區', '区').replace('縣', '县').replace('鄉', '乡').replace('鎮', '镇');
                String city = d.optString("city", "").replace('區', '区').replace('縣', '县');
                String dist = d.optString("locality", "").replace('區', '区').replace('縣', '县');
                String base = prov;
                if (!city.isEmpty() && !base.contains(city)) base += city;
                if (!dist.isEmpty() && !base.contains(dist)) base += dist;
                String town = "";
                JSONObject info = d.optJSONObject("localityInfo");
                JSONArray admin = info == null ? null : info.optJSONArray("administrative");
                if (admin != null) {
                    for (int i = 0; i < admin.length(); i++) {
                        JSONObject a = admin.optJSONObject(i);
                        if (a != null && a.optInt("adminLevel", 0) == 8) {
                            town = a.optString("name", "").replace('區', '区').replace('縣', '县').replace('鄉', '乡').replace('鎮', '镇');
                            break;
                        }
                    }
                }
                if (!town.isEmpty() && !base.contains(town)) base += town;
                if (!base.isEmpty()) return new String[]{base, ""};
            }
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return null;
    }

    // ---------- 转发到 Mac（总结 / 补传） ----------

    private void proxyToMac(OutputStream out, String method, String path, byte[] body, int readTimeoutMs) throws IOException {
        proxyToMac(out, method, path, body, readTimeoutMs, "需要连接到家里的 Mac 才能生成总结（回到家连上 Wi-Fi 再试，或直接打开 Mac 的页面）");
    }

    private void proxyToMac(OutputStream out, String method, String path, byte[] body, int readTimeoutMs, String errMsg) throws IOException {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MAC + path).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(3000);
            c.setReadTimeout(readTimeoutMs);
            if (body != null && body.length > 0) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(body.length);
                try (OutputStream os = c.getOutputStream()) { os.write(body); }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            if (in != null) {
                byte[] buf = new byte[16384]; int r;
                while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
                in.close();
            }
            byte[] data = bo.toByteArray();
            if (data.length == 0) {
                JSONObject o = new JSONObject();
                o.put("ok", false); o.put("err", "Mac 返回空响应");
                data = o.toString().getBytes(StandardCharsets.UTF_8);
            }
            send(out, code >= 200 && code < 500 ? code : 502, "application/json; charset=utf-8", data, null);
        } catch (Exception e) {
            JSONObject o = new JSONObject();
            try {
                o.put("ok", false);
                o.put("err", errMsg);
            } catch (Exception ignored) { }
            sendJson(out, 200, o);
        } finally {
            if (c != null) c.disconnect();
        }
    }

    // 手机从 Mac 补传的边界：只补最近 3 天里缺的段，单次最多 300MB（更早的不会自动拉到手机）
    private static final long BACKFILL_MAX_AGE_MS = 3L * 24 * 3600 * 1000;
    private static final long BACKFILL_MAX_BYTES = 300L * 1024 * 1024;
    public volatile long lastBackfillBytes = 0;
    public volatile int lastBackfillSkippedOld = 0, lastBackfillFailed = 0;
    public volatile boolean lastBackfillCapped = false;

    private void handleBackfill(OutputStream out) throws IOException {
        JSONObject res = new JSONObject();
        try {
            int na = backfillFromMac();
            if (na > 0) peerDirty = true;
            res.put("ok", true); res.put("audio", na);
            res.put("bytes", lastBackfillBytes);
            res.put("mb", Math.round(lastBackfillBytes / 1048576.0 * 10) / 10.0);
            res.put("skippedOld", lastBackfillSkippedOld);
            res.put("failed", lastBackfillFailed);
            res.put("capped", lastBackfillCapped);
        } catch (Exception e) {
            try { res.put("ok", false); res.put("err", "需要连接家里的 Wi-Fi（能访问 Mac）才能补传：" + e.getMessage()); } catch (Exception ignored) { }
        }
        sendJson(out, 200, res);
    }

    // 手机 → Mac：手机上有、Mac 上没有的录音补传回 Mac
    public volatile long lastPushBytes = 0;
    public volatile int lastPushMissing = 0;
    public volatile int lastPushFailed = 0;

    private void handlePush(OutputStream out) throws IOException {
        JSONObject res = new JSONObject();
        try {
            int n = pushToMac();
            res.put("ok", true);
            res.put("audio", n);
            res.put("missing", lastPushMissing);
            res.put("failed", lastPushFailed);
            res.put("mb", Math.round(lastPushBytes / 1048576.0 * 10) / 10.0);
        } catch (Exception e) {
            try { res.put("ok", false); res.put("err", "需要连接家里的 Wi-Fi（能访问 Mac）才能补传：" + e.getMessage()); } catch (Exception ignored) { }
        }
        sendJson(out, 200, res);
    }

    private byte[] readFileBytes(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f);
             ByteArrayOutputStream bo = new ByteArrayOutputStream((int) Math.min(f.length(), 16 * 1024 * 1024))) {
            byte[] buf = new byte[16384]; int r;
            while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            return bo.toByteArray();
        }
    }

    /** 把手机上有、Mac 上没有的录音（以及定位日志）传回 Mac，返回上传成功的段数。 */
    public synchronized int pushToMac() throws IOException {
        lastPushBytes = 0; lastPushMissing = 0; lastPushFailed = 0;
        Set<String> macSet = new HashSet<>();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MAC + "/api/export/list").openConnection();
            c.setConnectTimeout(2500); c.setReadTimeout(8000);
            if (c.getResponseCode() != 200) throw new IOException("Mac 状态 " + c.getResponseCode());
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192]; int r; while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            }
            JSONObject listing;
            try { listing = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8)); }
            catch (Exception e) { throw new IOException("bad listing"); }
            JSONArray segs = listing.optJSONArray("segs");
            if (segs != null) for (int i = 0; i < segs.length(); i++) {
                try { macSet.add(segs.getJSONObject(i).optString("name", "")); } catch (Exception ignored) { }
            }
        } finally {
            if (c != null) c.disconnect();
        }
        int added = 0;
        File[] fs = audioDir.listFiles();
        if (fs == null) return 0;
        List<File> arr = new ArrayList<>();
        for (File f : fs) {
            String nm = f.getName();
            if (nm.endsWith(".m4a") && REC_NAME.matcher(nm).matches() && f.length() > 1024) arr.add(f);
        }
        Collections.sort(arr, (a, b) -> a.getName().compareTo(b.getName()));
        for (File f : arr) {
            if (macSet.contains(f.getName())) continue;
            lastPushMissing++;
            try {
                byte[] data = readFileBytes(f);
                if (uploadToMac(f.getName(), data)) { added++; lastPushBytes += data.length; }
                else lastPushFailed++;
            } catch (Exception e) {
                lastPushFailed++;
            }
        }
        // 定位日志也一起传回（Mac 端按行去重；成功后记下位置，后续只增量传）
        try {
            if (locFile.isFile() && locFile.length() > 0 && locFile.length() < 8 * 1024 * 1024) {
                if (uploadToMac("loc.jsonl", readFileBytes(locFile))) {
                    synchronized (lock) { locSent = locFile.length(); locDirty = false; saveLocOff(); }
                }
            }
        } catch (Exception ignored) { }
        return added;
    }

    private boolean uploadToMac(String name, byte[] data) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MAC + "/upload").openConnection();
            c.setRequestMethod("PUT");
            c.setDoOutput(true);
            c.setConnectTimeout(3000);
            c.setReadTimeout(60000);
            c.setRequestProperty("X-Filename", name);
            c.setRequestProperty("Content-Type", "application/octet-stream");
            c.setFixedLengthStreamingMode(data.length);
            try (OutputStream os = c.getOutputStream()) { os.write(data); os.flush(); }
            int code = c.getResponseCode();
            if (code == 200) {
                ByteArrayOutputStream bo = new ByteArrayOutputStream();
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[4096]; int r; while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
                }
                try { return new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8)).optBoolean("ok", false); }
                catch (Exception e) { return false; }
            }
            return false;
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 从 Mac 拉取本机缺少的录音和定位日志，返回新增录音段数。 */
    public synchronized int backfillFromMac() throws IOException {
        int added = 0;
        lastBackfillBytes = 0; lastBackfillFailed = 0; lastBackfillSkippedOld = 0; lastBackfillCapped = false;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MAC + "/api/export/list").openConnection();
            c.setConnectTimeout(2500); c.setReadTimeout(8000);
            if (c.getResponseCode() != 200) throw new IOException("Mac 状态 " + c.getResponseCode());
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[8192]; int r; while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            }
            JSONObject listing;
            try { listing = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8)); }
            catch (Exception e) { throw new IOException("bad listing"); }
            JSONArray segs = listing.optJSONArray("segs");
            if (segs != null) {
                // 按时间从新到旧处理；太旧的（超过 3 天）跳过，总量超过 300MB 就停
                List<JSONObject> arr = new ArrayList<>();
                for (int i = 0; i < segs.length(); i++) {
                    try { arr.add(segs.getJSONObject(i)); } catch (Exception ignored) { }
                }
                Collections.sort(arr, (a, b) -> Long.compare(b.optLong("ts", 0), a.optLong("ts", 0)));
                long cutoff = System.currentTimeMillis() - BACKFILL_MAX_AGE_MS;
                for (JSONObject so : arr) {
                    String name = so.optString("name", "");
                    if (!REC_NAME.matcher(name).matches()) continue;
                    File dest = new File(audioDir, name);
                    if (dest.exists() && dest.length() > 1024) continue;
                    long ts = so.optLong("ts", 0);
                    if (ts > 0 && ts < cutoff) { lastBackfillSkippedOld++; continue; }
                    if (lastBackfillBytes >= BACKFILL_MAX_BYTES) { lastBackfillCapped = true; continue; }
                    long expected = so.optLong("size", 0);
                    if (expected > BACKFILL_MAX_BYTES - lastBackfillBytes) { lastBackfillCapped = true; continue; }
                    byte[] data;
                    try { data = downloadAudio(name); }
                    catch (IOException e) { lastBackfillFailed++; continue; }
                    if (data == null || (expected > 0 && data.length != expected)) { lastBackfillFailed++; continue; }
                    if (lastBackfillBytes + data.length > BACKFILL_MAX_BYTES) { lastBackfillCapped = true; continue; }
                    // 下载期间也可能已从蓝牙收到。所有渠道经同一把锁提交，避免互相覆盖或重复统计。
                    int stored = saveAudio(name, data);
                    if (stored < 0) { lastBackfillFailed++; continue; }
                    if (stored == 0) continue;
                    added++;
                    lastBackfillBytes += data.length;
                }
            }
            // 定位日志：补充 Mac 有、手机没有的行
            try {
                HttpURLConnection lc = (HttpURLConnection) new URL(MAC + "/api/export/loc").openConnection();
                lc.setConnectTimeout(2500); lc.setReadTimeout(8000);
                if (lc.getResponseCode() == 200) {
                    ByteArrayOutputStream lb = new ByteArrayOutputStream();
                    try (InputStream in = lc.getInputStream()) {
                        byte[] buf = new byte[8192]; int r; while ((r = in.read(buf)) > 0) lb.write(buf, 0, r);
                    }
                    String text = new String(lb.toByteArray(), StandardCharsets.UTF_8);
                    synchronized (lock) {
                        int n = 0;
                        try (FileOutputStream fos = new FileOutputStream(locFile, true)) {
                            for (String line : text.split("\\r?\\n")) {
                                line = line.trim();
                                if (line.isEmpty() || seenLoc.contains(line)) continue;
                                try { new JSONObject(line); } catch (Exception e) { continue; }
                                seenLoc.add(line);
                                fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                                n++;
                            }
                            if (n > 0) fos.flush();
                        }
                    }
                }
                lc.disconnect();
            } catch (Exception ignored) { }
            return added;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 取 Mac 上“单独传到手机”的待传录音（电脑网页上点某段的「传到手机」）。返回新增段数。 */
    public synchronized int pullInbox() {
        List<String> names = new ArrayList<>();
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MAC + "/api/phone/inbox").openConnection();
            c.setConnectTimeout(1200); c.setReadTimeout(2500);
            if (c.getResponseCode() != 200) return 0;
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            try (InputStream in = c.getInputStream()) {
                byte[] buf = new byte[4096]; int r; while ((r = in.read(buf)) > 0) bo.write(buf, 0, r);
            }
            JSONObject o = new JSONObject(new String(bo.toByteArray(), StandardCharsets.UTF_8));
            JSONArray arr = o.optJSONArray("names");
            if (arr != null) for (int i = 0; i < arr.length(); i++) {
                String nm = arr.optString(i, "");
                if (REC_NAME.matcher(nm).matches()) names.add(nm);
            }
        } catch (Exception e) {
            return 0;
        } finally {
            if (c != null) c.disconnect();
        }
        int added = 0;
        for (String name : names) {
            try {
                File dest = new File(audioDir, name);
                if (!(dest.exists() && dest.length() > 1024)) {
                    byte[] data = downloadAudio(name);
                    if (data == null) continue;
                    int stored = saveAudio(name, data);
                    if (stored < 0) continue;
                    if (stored > 0) added++;
                }
                ackInbox(name);
            } catch (Exception e) {
                log.log("inbox item failed " + name + " " + e);
            }
        }
        if (added > 0) peerDirty = true;
        return added;
    }

    private byte[] downloadAudio(String name) throws IOException {
        HttpURLConnection d = (HttpURLConnection) new URL(MAC + "/audio/" + name).openConnection();
        try {
            d.setInstanceFollowRedirects(false);
            d.setConnectTimeout(3000); d.setReadTimeout(30000);
            if (d.getResponseCode() != 200) return null;
            long expected = d.getContentLengthLong();
            if (expected > 64 * 1024 * 1024) return null;
            try (InputStream in = d.getInputStream(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    if (out.size() + n > 64 * 1024 * 1024) return null;
                    out.write(buf, 0, n);
                }
                if (out.size() < 1024 || (expected >= 0 && out.size() != expected)) return null;
                return out.toByteArray();
            }
        } finally { d.disconnect(); }
    }

    private void ackInbox(String name) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(MAC + "/api/phone/inbox/ack?name=" + name).openConnection();
            c.setRequestMethod("POST");
            c.setConnectTimeout(2000); c.setReadTimeout(4000);
            c.setDoOutput(true);
            c.setFixedLengthStreamingMode(0);
            c.getResponseCode();
        } catch (Exception ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** 蓝牙上传只允许定位日志和 m4a 录音文件名。 */
    public boolean btNameAllowed(String name) {
        return "loc.jsonl".equals(name) || (name != null && REC_NAME.matcher(name).matches());
    }

    /** 蓝牙收到的手表文件：写入本机缓存，并标记回到家里 Wi‑Fi 后自动补传到 Mac。 */
    public boolean ingestBtFile(String name, byte[] data) {
        if (name == null || data == null || data.length == 0) return false;
        if ("loc.jsonl".equals(name)) {
            int added = mergeLoc(data);
            if (added > 0) locDirty = true;
            return added >= 0;
        }
        if (!REC_NAME.matcher(name).matches()) return false;
        int r = saveAudio(name, data);
        if (r < 0) {
            btFileError = r == -2 ? "发现同名但内容不同的录音，已保留手机和手表上的原文件。" :
                    "手机未能保存录音，请检查存储空间。手表会保留待传文件。";
            return false;
        }
        btFileError = "";
        if (r > 0) {
            peerDirty = true;
            needPushToMac = true;
            lastBtAudio = System.currentTimeMillis();
        }
        log.log("bt saved audio " + data.length + " bytes" + (r == 0 ? " (dup)" : ""));
        return true;
    }

    /** 把一段 loc.jsonl 文本按行去重追加到本机日志，返回新增行数（出错返回 -1）。 */
    private int mergeLoc(byte[] data) {
        int added = 0;
        String text = new String(data, StandardCharsets.UTF_8);
        synchronized (lock) {
            try (FileOutputStream fos = new FileOutputStream(locFile, true)) {
                for (String line : text.split("\\r?\\n")) {
                    line = line.trim();
                    if (line.isEmpty() || seenLoc.contains(line)) continue;
                    try { new JSONObject(line); } catch (Exception e) { continue; }
                    seenLoc.add(line);
                    fos.write((line + "\n").getBytes(StandardCharsets.UTF_8));
                    added++;
                }
                fos.flush();
                try { fos.getFD().sync(); } catch (Exception ignored) { }
            } catch (Exception e) {
                return -1;
            }
        }
        return added;
    }

    private static boolean identical(File file, byte[] data) throws IOException {
        if (file.length() != data.length) return false;
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[32768];
            int n, position = 0;
            while ((n = in.read(buffer)) != -1) {
                if (position + n > data.length) return false;
                for (int i = 0; i < n; i++) if (buffer[i] != data[position++]) return false;
            }
            return position == data.length;
        }
    }
    /** 1=新保存，0=逐字节相同，-1=失败，-2=同名不同内容，保留原件。 */
    private int saveAudio(String name, byte[] data) {
        audioDir.mkdirs();
        File dest = new File(audioDir, name);
        synchronized (lock) {
            try {
                if (dest.isFile() && dest.length() > 0) return identical(dest, data) ? 0 : -2;
                File tmp = new File(audioDir, name + ".part");
                try (FileOutputStream fos = new FileOutputStream(tmp)) {
                    fos.write(data); fos.flush();
                    try { fos.getFD().sync(); } catch (Exception ignored) { }
                }
                // 临时文件与目标在同一目录。移动失败时保留现有文件，不向手表返回假成功。
                if (tmp.length() != data.length || !tmp.renameTo(dest)) {
                    tmp.delete();
                    return -1;
                }
                return dest.length() == data.length ? 1 : -1;
            } catch (Exception e) {
                log.log("save audio failed " + name + " " + e);
                return -1;
            }
        }
    }

    private void handleUpload(OutputStream out, String name, byte[] data) throws IOException {
        if (name == null || name.isEmpty() || data.length == 0) { sendJson(out, 400, err("empty")); return; }
        if ("loc.jsonl".equals(name)) {
            int added = mergeLoc(data);
            if (added < 0) { sendJson(out, 500, err("write failed")); return; }
            JSONObject o = new JSONObject();
            try { o.put("ok", true); o.put("added", added); } catch (Exception ignored) { }
            sendJson(out, 200, o);
            return;
        }
        if (!REC_NAME.matcher(name).matches()) { sendJson(out, 400, err("bad name")); return; }
        int r = saveAudio(name, data);
        if (r < 0) { sendJson(out, 500, err("write failed")); return; }
        if (r > 0) {
            log.log("saved audio " + name + " " + data.length + " bytes");
            peerDirty = true;
        }
        JSONObject o = new JSONObject();
        try { o.put("ok", true); o.put("saved", name); if (r == 0) o.put("dup", true); } catch (Exception ignored) { }
        sendJson(out, 200, o);
    }

    private void handleDelete(OutputStream out, String name) throws IOException {
        if (name == null || !REC_NAME.matcher(name).matches()) { sendJson(out, 400, err("bad name")); return; }
        File f = new File(audioDir, name);
        boolean ok;
        synchronized (lock) { ok = f.exists() && f.delete(); }
        if (!ok) { sendJson(out, 404, err("missing")); return; }
        log.log("deleted audio " + name);
        JSONObject o = new JSONObject();
        try { o.put("ok", true); o.put("deleted", name); } catch (Exception ignored) { }
        sendJson(out, 200, o);
    }

    /** 仅供本机网页回听尚未补传的录音。转发 Range，不落盘，不进入接收队列。 */
    private void streamMacAudio(OutputStream out, String name, String range) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(MAC + "/audio/" + name).openConnection();
        c.setConnectTimeout(3000);
        c.setReadTimeout(20000);
        c.setInstanceFollowRedirects(false);
        c.setRequestProperty("Accept-Encoding", "identity");
        if (range != null && range.matches("bytes=\\d*-\\d*")) c.setRequestProperty("Range", range);
        boolean started = false;
        try {
            int status = c.getResponseCode();
            if (status != 200 && status != 206) {
                if (status == 416) {
                    Map<String, String> h = new HashMap<>();
                    String value = c.getHeaderField("Content-Range");
                    if (value != null) h.put("Content-Range", value);
                    send(out, 416, "audio/mp4", new byte[0], h);
                } else {
                    sendJson(out, status == 404 ? 404 : 502, err("Mac 录音不可用"));
                }
                return;
            }
            try (InputStream in = c.getInputStream()) {
                StringBuilder hdr = new StringBuilder(status == 206 ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n");
                hdr.append("Content-Type: audio/mp4\r\nAccept-Ranges: bytes\r\nCache-Control: no-store\r\n");
                for (String k : new String[]{"Content-Length", "Content-Range"}) {
                    String v = c.getHeaderField(k);
                    if (v != null) hdr.append(k).append(": ").append(v).append("\r\n");
                }
                hdr.append("Connection: close\r\n\r\n");
                started = true;
                out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
                byte[] buf = new byte[32768];
                int n;
                while ((n = in.read(buf)) != -1) out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException e) {
            if (!started) sendJson(out, 502, err("需要连接到 Mac 才能播放此录音"));
        } finally {
            c.disconnect();
        }
    }

    private void handleAudio(OutputStream out, String name, String range) throws IOException {
        if (name == null || !REC_NAME.matcher(name).matches()) { sendJson(out, 400, err("bad name")); return; }
        File f = new File(audioDir, name);
        if (!f.isFile()) { sendJson(out, 404, err("missing")); return; }
        long size = f.length();
        long start = 0, end = size - 1;
        boolean partial = false;
        if (range != null) {
            Matcher m = Pattern.compile("bytes=(\\d*)-(\\d*)").matcher(range);
            if (m.find()) {
                String a = m.group(1), b = m.group(2);
                if (!a.isEmpty()) start = Long.parseLong(a);
                if (!b.isEmpty()) end = Long.parseLong(b);
                if (a.isEmpty() && !b.isEmpty()) { start = Math.max(0, size - Long.parseLong(b)); end = size - 1; }
                end = Math.min(end, size - 1);
                if (start > end || start >= size) {
                    String hdr = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */" + size + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n";
                    out.write(hdr.getBytes(StandardCharsets.UTF_8)); out.flush();
                    return;
                }
                partial = true;
            }
        }
        long len = end - start + 1;
        StringBuilder hdr = new StringBuilder();
        hdr.append("HTTP/1.1 ").append(partial ? 206 : 200).append(partial ? " Partial Content" : " OK").append("\r\n");
        hdr.append("Content-Type: audio/mp4\r\n");
        hdr.append("Accept-Ranges: bytes\r\n");
        hdr.append("Content-Length: ").append(len).append("\r\n");
        hdr.append("Cache-Control: no-store\r\n");
        if (partial) hdr.append("Content-Range: bytes ").append(start).append('-').append(end).append('/').append(size).append("\r\n");
        hdr.append("Connection: close\r\n\r\n");
        out.write(hdr.toString().getBytes(StandardCharsets.UTF_8));
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(start);
            byte[] buf = new byte[16384];
            long left = len;
            while (left > 0) {
                int r = raf.read(buf, 0, (int) Math.min(buf.length, left));
                if (r <= 0) break;
                out.write(buf, 0, r);
                left -= r;
            }
            out.flush();
        } catch (IOException ignored) {
            // 客户端拖动进度条会主动断开，忽略
        }
    }

    private void sendApk(OutputStream out) throws IOException {
        if (apkFile == null || !apkFile.isFile()) { sendJson(out, 404, err("missing")); return; }
        byte[] data = readBytes(apkFile);
        Map<String, String> extra = new HashMap<>();
        extra.put("Content-Disposition", "attachment; filename=\"LifelogPhone.apk\"");
        send(out, 200, "application/vnd.android.package-archive", data, extra);
    }

    // ---------- 持久化 ----------

    private void saveCmdsLocked() {
        try { writeText(cmdsFile, new JSONArray(cmds).toString()); } catch (Exception ignored) { }
    }

    private void saveStatusLocked() {
        try { writeText(statusFile, watch.toString()); } catch (Exception ignored) { }
    }

    // ---------- 工具 ----------

    private List<String> listAudioNames() {
        List<String> names = new ArrayList<>();
        File[] files = audioDir.listFiles();
        if (files != null) for (File f : files) if (REC_NAME.matcher(f.getName()).matches() && f.isFile()) names.add(f.getName());
        Collections.sort(names, Collections.reverseOrder());
        return names;
    }

    private long parseRec(String name) {
        Matcher m = REC_NAME.matcher(name);
        if (!m.matches()) return 0;
        try {
            Calendar c = Calendar.getInstance();
            c.set(Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)) - 1, Integer.parseInt(m.group(3)),
                    Integer.parseInt(m.group(4)), Integer.parseInt(m.group(5)), Integer.parseInt(m.group(6)));
            c.set(Calendar.MILLISECOND, 0);
            return c.getTimeInMillis();
        } catch (Exception e) { return 0; }
    }

    private static JSONObject err(String msg) {
        JSONObject o = new JSONObject();
        try { o.put("ok", false); o.put("err", msg); } catch (Exception ignored) { }
        return o;
    }

    private void sendJson(OutputStream out, int code, JSONObject obj) throws IOException {
        send(out, code, "application/json; charset=utf-8", obj.toString().getBytes(StandardCharsets.UTF_8), null);
    }

    private void send(OutputStream out, int code, String ctype, byte[] body, Map<String, String> extra) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(code == 200 ? "OK" : code == 404 ? "Not Found" : code == 400 ? "Bad Request" : "Response").append("\r\n");
        sb.append("Content-Type: ").append(ctype).append("\r\n");
        sb.append("Content-Length: ").append(body.length).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Connection: close\r\n");
        if (extra != null) for (Map.Entry<String, String> e : extra.entrySet()) sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        out.write(body);
        out.flush();
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        boolean any = false;
        while ((c = in.read()) != -1) {
            any = true;
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) break;
        }
        if (!any) return null;
        return new String(b.toByteArray(), StandardCharsets.UTF_8);
    }

    private static byte[] readFully(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) break;
            off += r;
        }
        if (off == n) return buf;
        byte[] out = new byte[off];
        System.arraycopy(buf, 0, out, 0, off);
        return out;
    }

    private static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<>();
        if (q == null || q.isEmpty()) return m;
        for (String kv : q.split("&")) {
            int i = kv.indexOf('=');
            if (i <= 0) continue;
            try { m.put(decode(kv.substring(0, i)), decode(kv.substring(i + 1))); } catch (Exception ignored) { }
        }
        return m;
    }

    private static String decode(String s) {
        try { return URLDecoder.decode(s, "UTF-8"); } catch (Exception e) { return s; }
    }

    private static byte[] readBytes(File f) throws IOException {
        long len = f.length();
        if (len > 64L * 1024 * 1024) throw new IOException("too big");
        byte[] buf = new byte[(int) len];
        try (FileInputStream in = new FileInputStream(f)) {
            int off = 0;
            while (off < buf.length) {
                int r = in.read(buf, off, buf.length - off);
                if (r < 0) break;
                off += r;
            }
            if (off == buf.length) return buf;
            byte[] o = new byte[off];
            System.arraycopy(buf, 0, o, 0, off);
            return o;
        }
    }

    private static String readText(File f) throws IOException {
        return new String(readBytes(f), StandardCharsets.UTF_8);
    }

    private static void writeText(File f, String s) throws IOException {
        File tmp = new File(f.getParentFile(), f.getName() + ".tmp");
        try (FileOutputStream fos = new FileOutputStream(tmp)) {
            fos.write(s.getBytes(StandardCharsets.UTF_8));
            fos.flush();
            try { fos.getFD().sync(); } catch (Exception ignored) { }
        }
        if (f.exists()) f.delete();
        tmp.renameTo(f);
    }
}
