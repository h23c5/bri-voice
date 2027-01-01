package com.dsh.v4tune.optin;

import com.dsh.v4tune.model.Song;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.UUID;

/**
 * Opt-in user-experience sharing, wire-compatible with BriTune 1.2.
 *
 * <p>Nothing is uploaded unless the user accepted the programme for this exact app version.
 * The payload is the dedicated training JSON ({@link TrainingProject}), never a project file or
 * audio. It contains notes, lyrics, phonemes and tuning curves only - no paths, project names,
 * audio clips or user/machine identifiers. sampleId is a fresh random UUID per exported snapshot.
 * The receiver and format are the same as BriTune: POST /api/v1/projects, format
 * britune-training-project v1, program ux-optimization.</p>
 */
public final class OptIn {
    public static final String PROGRAM = "ux-optimization";
    public static final String DEFAULT_ENDPOINT = "https://residential-bee-d9fchs11027eaa35-1428039459.ap-shanghai.app.tcloudbase.com/api/v1/projects";
    public static final String LOCAL_FALLBACK_ENDPOINT = "http://127.0.0.1:8790/api/v1/projects";
    public static final String ACCEPTED = "accepted";
    public static final String DECLINED = "declined";
    private OptIn() { }

    public interface Listener { void onState(String state, String message); }

    public static final class ShareResult {
        public final String state, message, sampleId;
        public final File queued;
        public final int httpStatus;
        public ShareResult(String state, String message, String sampleId, File queued, int httpStatus) {
            this.state = state; this.message = message; this.sampleId = sampleId; this.queued = queued; this.httpStatus = httpStatus;
        }
    }
    public static final class UploadResponse {
        public final int status; public final String body;
        public UploadResponse(int status, String body) { this.status = status; this.body = body; }
    }

    public static boolean isLoopback(String host) {
        if (host == null) return false;
        String h = host.toLowerCase(Locale.ROOT);
        return h.equals("127.0.0.1") || h.equals("localhost") || h.equals("::1") || h.equals("[::1]");
    }

    /** HTTPS is mandatory outside loopback so lyrics/curves are never sent in clear text. */
    public static String validateEndpoint(String value) {
        if (value == null || value.trim().length() == 0) throw new IllegalArgumentException("没有配置数据接收地址");
        try {
            URI u = new URI(value.trim());
            String ep = u.getPath();
            if (ep == null || ep.length() == 0 || ep.equals("/")) {
                u = new URI(u.getScheme(), u.getUserInfo(), u.getHost(), u.getPort(), "/api/v1/projects", null, null);
            }
            if (u.getHost() == null || u.getHost().length() == 0) throw new IllegalArgumentException("数据接收地址无效");
            if (u.getUserInfo() != null || u.getFragment() != null) throw new IllegalArgumentException("数据接收地址不能带用户信息或片段");
            boolean local = isLoopback(u.getHost());
            if (!local && !"https".equalsIgnoreCase(u.getScheme()))
                throw new IllegalArgumentException("数据接收地址必须使用 HTTPS（避免歌词与曲线被明文传输）");
            if (local && !"http".equalsIgnoreCase(u.getScheme()) && !"https".equalsIgnoreCase(u.getScheme()))
                throw new IllegalArgumentException("本机接收地址必须是 http 或 https");
            if (u.getPort() == 0 || u.getPort() > 65535) throw new IllegalArgumentException("端口无效");
            return u.toString().replaceAll("/+$", "");
        } catch (IllegalArgumentException e) { throw e; }
          catch (Exception e) { throw new IllegalArgumentException("数据接收地址无效"); }
    }

    public static String buildPayload(Song song, String version, long createdAt, String sampleId) throws Exception {
        return TrainingProject.toJson(song, version, createdAt, sampleId);
    }

    /** POSTs exactly this JSON; returns 2xx responses and keeps the raw body for diagnostics. */
    public static UploadResponse post(String json, String endpoint, String token, String version) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        String target = validateEndpoint(endpoint);
        HttpURLConnection c = (HttpURLConnection) new URL(target).openConnection();
        c.setConnectTimeout(10000);
        c.setReadTimeout(45000);
        c.setInstanceFollowRedirects(false);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        c.setRequestProperty("User-Agent", "BriVoice/" + (version == null ? "" : version));
        c.setRequestProperty("X-BriTune-Program", PROGRAM);
        c.setRequestProperty("X-BriTune-Version", version == null ? "" : version);
        c.setRequestProperty("X-BriVoice-UserExperience", version == null ? "" : version);
        if (token != null && token.length() > 0) c.setRequestProperty("Authorization", "Bearer " + token);
        try {
            OutputStream o = c.getOutputStream();
            try { o.write(bytes); } finally { try { o.close(); } catch (Throwable ignored) { } }
            int code = c.getResponseCode();
            InputStream in = code >= 200 && code < 400 ? c.getInputStream() : c.getErrorStream();
            String body = "";
            if (in != null) {
                try {
                    ByteArrayOutputStream b = new ByteArrayOutputStream();
                    byte[] buf = new byte[1024];
                    int n;
                    while ((n = in.read(buf)) > 0 && b.size() < 65536) b.write(buf, 0, n);
                    body = new String(b.toByteArray(), StandardCharsets.UTF_8);
                } finally { try { in.close(); } catch (Throwable ignored) { } }
            }
            if (code < 200 || code >= 300) throw new IOException("接收服务返回 HTTP " + code + (body.length() == 0 ? "" : "：" + shorten(body, 300)));
            return new UploadResponse(code, body);
        } finally { c.disconnect(); }
    }

    /** Builds the snapshot and shares it; network failures are queued, never thrown. */
    public static ShareResult share(Song song, String version, File outboxDir, String endpoint, String token, Listener listener) {
        String sampleId = UUID.randomUUID().toString();
        try {
            String json = buildPayload(song, version, System.currentTimeMillis(), sampleId);
            return shareJson(json, version, outboxDir, endpoint, token, listener);
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            ShareResult r = new ShareResult("skipped", "无法生成训练样本：" + msg, sampleId, null, 0);
            if (listener != null) listener.onState(r.state, r.message);
            return r;
        }
    }

    /** Validates and saves the pending copy first, removes it only after a real 2xx response. */
    public static ShareResult shareJson(String json, String version, File outboxDir, String endpoint, String token, Listener listener) {
        File pending = null;
        String sampleId = "";
        try {
            TrainingProject.Loaded check = TrainingProject.parse(json);
            sampleId = check.sampleId;
            if (check.noteCount() == 0 || check.tracks.isEmpty()) {
                ShareResult r = new ShareResult("skipped", "工程没有可共享的音符，未上传", sampleId, null, 0);
                if (listener != null) listener.onState(r.state, r.message);
                return r;
            }
            if (listener != null) listener.onState("uploading", "正在上传体验优化样本…");
            if (outboxDir == null) throw new IOException("没有本机待上传目录");
            if (!outboxDir.isDirectory() && !outboxDir.mkdirs()) throw new IOException("无法建立待上传目录");
            pending = new File(outboxDir, sampleId + ".json");
            write(pending, json.getBytes(StandardCharsets.UTF_8));
            UploadResponse resp = post(json, endpoint, token, version);
            if (pending.isFile()) pending.delete();
            ShareResult r = new ShareResult("uploaded", "已上传体验优化样本（仅音符与调音参数，不含音频/路径/工程名）", sampleId, null, resp.status);
            if (listener != null) listener.onState(r.state, r.message);
            return r;
        } catch (Throwable t) {
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            ShareResult r = new ShareResult("queued", "上传未完成，已保存在本机待上传目录：" + msg, sampleId, pending, 0);
            if (listener != null) listener.onState(r.state, r.message);
            return r;
        }
    }

    /** Retry every .json in the outbox; only validated training JSON is sent. */
    public static int flushOutbox(File outboxDir, String version, String endpoint, String token, Listener listener) {
        int ok = 0;
        File[] fs = outboxDir == null ? null : outboxDir.listFiles();
        if (fs == null) return 0;
        for (File f : fs) {
            if (!f.isFile() || !f.getName().endsWith(".json")) continue;
            try {
                String json = new String(readAll(f), StandardCharsets.UTF_8);
                TrainingProject.Loaded check = TrainingProject.parse(json);
                if (listener != null) listener.onState("uploading", "正在重试上传 " + check.sampleId.substring(0, Math.min(8, check.sampleId.length())) + "…");
                post(json, endpoint, token, version);
                f.delete();
                ok++;
                if (listener != null) listener.onState("uploaded", "已上传待传样本 " + check.sampleId);
            } catch (Throwable t) {
                String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
                if (listener != null) listener.onState("queued", "待上传样本仍在本机：" + msg);
            }
        }
        return ok;
    }

    public static int pendingCount(File outboxDir) {
        File[] fs = outboxDir == null ? null : outboxDir.listFiles();
        int n = 0;
        if (fs != null) for (File f : fs) if (f.isFile() && f.getName().endsWith(".json")) n++;
        return n;
    }

    private static void write(File f, byte[] data) throws IOException {
        File d = f.getParentFile();
        if (d != null && !d.isDirectory()) d.mkdirs();
        FileOutputStream o = new FileOutputStream(f);
        try { o.write(data); } finally { try { o.close(); } catch (Throwable ignored) { } }
    }
    private static byte[] readAll(File f) throws IOException {
        FileInputStream in = new FileInputStream(f);
        try {
            ByteArrayOutputStream b = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
            return b.toByteArray();
        } finally { try { in.close(); } catch (Throwable ignored) { } }
    }
    private static String shorten(String s, int n) {
        if (s == null) return "";
        String t = s.replace('\n', ' ').replace('\r', ' ');
        return t.length() <= n ? t : t.substring(0, n) + "…";
    }
}
