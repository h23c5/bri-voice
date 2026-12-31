package com.dsh.v4tune.ai;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Locale;
import java.util.Map;

/** Contract of the small, score-to-curves BriTune-Net repository package. */
final class ModelArtifact {
    static final int MAX_MANIFEST_BYTES = 64 * 1024;
    final String version, name, url, sha256, arch;
    final long size;

    private ModelArtifact(String version, String name, String url, String sha256, String arch, long size) {
        this.version = version; this.name = name; this.url = url;
        this.sha256 = sha256; this.arch = arch; this.size = size;
    }

    static ModelArtifact parse(String json) throws IOException {
        checkContainer(json);
        Map<String, Object> m = Json.asMap(Json.parse(json));
        if (m == null) throw new IOException("模型清单不是 JSON 对象");
        // Older manifests have no schema or routing fields. A declared schema must match.
        boolean typed = m.containsKey("schema");
        if (typed && Json.num(m, "schema", -1) != 1) throw new IOException("不支持的模型清单版本");
        String id = Json.str(m, "id", typed || m.containsKey("id") ? "" : "britune-net");
        String runtime = Json.str(m, "runtime", typed || m.containsKey("runtime") ? "" : "brtn-java");
        String task = Json.str(m, "task", typed || m.containsKey("task") ? "" : "score-to-curves");
        if (!"britune-net".equals(id) || !"brtn-java".equals(runtime) || !"score-to-curves".equals(task))
            throw new IOException("模型不兼容当前调音引擎");
        String version = Json.str(m, "version", "");
        String url = Json.str(m, "url", "");
        String hash = Json.str(m, "sha256", "").toLowerCase(Locale.US);
        double bytes = Json.num(m, "size", -1);
        if (!version.matches("[0-9][0-9A-Za-z._-]{0,31}") || !hash.matches("[0-9a-f]{64}")
                || bytes < 24 || bytes > LocalTuner.MAX_MODEL_BYTES || bytes != Math.rint(bytes))
            throw new IOException("模型清单缺少有效版本、大小或 SHA-256");
        requireHttps(url);
        String arch = Json.str(m, "arch", "");
        if ((typed || m.containsKey("arch")) && !arch.matches("[0-9]+-[0-9]+-[0-9]+-[0-9]+"))
            throw new IOException("模型清单缺少有效网络结构");
        return new ModelArtifact(version, Json.str(m, "name", "BriTune-Net"), url, hash, arch, (long) bytes);
    }

    // Json is also used for tolerant API response parsing. Keep malformed/truncated or deeply
    // nested remote manifests out of that parser without changing its other consumers.
    private static void checkContainer(String json) throws IOException {
        if (json == null || json.length() > MAX_MANIFEST_BYTES) throw new IOException("模型清单过大或为空");
        String text = json.trim();
        char[] stack = new char[16];
        int depth = 0;
        boolean inString = false, escaped = false;
        if (text.isEmpty() || text.charAt(0) != '{') throw new IOException("模型清单不是 JSON 对象");
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) escaped = false;
                else if (c == '\\') escaped = true;
                else if (c == '"') inString = false;
            } else if (c == '"') inString = true;
            else if (c == '{' || c == '[') {
                if (depth == stack.length) throw new IOException("模型清单嵌套过深");
                stack[depth++] = c == '{' ? '}' : ']';
            } else if (c == '}' || c == ']') {
                if (depth == 0 || stack[--depth] != c || (depth == 0 && i + 1 != text.length()))
                    throw new IOException("模型清单结构无效");
            }
        }
        if (inString || depth != 0) throw new IOException("模型清单不完整");
    }

    static void requireHttps(String url) throws IOException {
        try {
            URI u = URI.create(url);
            if ("https".equalsIgnoreCase(u.getScheme()) && u.getHost() != null && u.getUserInfo() == null) return;
        } catch (IllegalArgumentException ignored) { }
        throw new IOException("模型仓库只接受 HTTPS 地址");
    }

    LocalTuner.Model verify(File file) throws IOException {
        if (file.length() != size) throw new IOException("模型文件大小与清单不符");
        if (!sha256.equals(digest(file))) throw new IOException("模型校验失败（SHA-256 不匹配）");
        LocalTuner.Model model = LocalTuner.load(file);
        String shape = model.inDim + "-" + model.h1 + "-" + model.h2 + "-" + model.outDim;
        if (!arch.isEmpty() && !arch.equals(shape)) throw new IOException("模型结构与清单不符");
        return model;
    }

    interface Progress { void onBytes(long count); }

    static long copyBounded(InputStream in, OutputStream out, long limit, Progress progress) throws IOException {
        byte[] buf = new byte[8192];
        long count = 0;
        int n;
        while ((n = in.read(buf)) != -1) {
            if (count + n > limit) throw new IOException("模型数据超出声明大小或安全上限");
            out.write(buf, 0, n);
            count += n;
            if (progress != null) progress.onBytes(count);
        }
        return count;
    }

    static String digest(File f) throws IOException {
        final MessageDigest md;
        try { md = MessageDigest.getInstance("SHA-256"); }
        catch (NoSuchAlgorithmException e) { throw new IOException(e); }
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) != -1) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder(64);
        for (byte b : md.digest()) {
            sb.append(Character.forDigit((b >> 4) & 0xf, 16));
            sb.append(Character.forDigit(b & 0xf, 16));
        }
        return sb.toString();
    }
}
