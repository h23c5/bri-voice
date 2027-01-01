package com.dsh.v4tune.ai;

import android.content.Context;

import android.system.ErrnoException;
import android.system.Os;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the BriTune-Net weights out of the APK.
 *
 * <p>The app itself updates through {@link com.dsh.v4tune.update.Updater}; this class pulls the small
 * model file from the repository right after that, into {@code files/model}. The manifest is a tiny
 * JSON next to the weights:
 * <pre>
 * { "version": "1", "size": 54800, "sha256": "...",
 *   "url": "https://gitee.com/h23c5/bri-voice/raw/main/aimodel/britune-v1.bin" }
 * </pre>
 * A file already on disk is reused as-is, so the download happens once.
 */
public final class LocalModelStore {

    public static final String MANIFEST_URL =
            "https://gitee.com/h23c5/bri-voice/raw/main/aimodel/local-model.json";

    private static final int CONNECT_TIMEOUT = 15000;
    private static final int READ_TIMEOUT = 30000;

    private static LocalTuner.Model cached;
    private static boolean cachedUser;
    private static final Object UPDATE_LOCK = new Object();
    private static long installGeneration;

    private LocalModelStore() { }

    /** Progress is 0..1000; {@code done} carries either a model or a human readable error. */
    public interface Cb {
        void progress(int permille, String stage);
        void done(LocalTuner.Model model, String error);
    }

    public static File dir(Context ctx) {
        File d = new File(ctx.getFilesDir(), "model");
        if (!d.exists()) d.mkdirs();
        return d;
    }

    public static File file(Context ctx) { return new File(dir(ctx), "britune-v1.bin"); }

    /** which manifest version produced the file above; "imported" means the user supplied it */
    public static File versionFile(Context ctx) { return new File(dir(ctx), "local-model.version"); }

    public static String storedVersion(Context ctx) {
        try {
            File f = versionFile(ctx);
            if (!f.isFile() || f.length() > 128) return "";
            byte[] b = new byte[(int) f.length()];
            java.io.FileInputStream in = new java.io.FileInputStream(f);
            try { int off = 0; while (off < b.length) { int n = in.read(b, off, b.length - off); if (n <= 0) break; off += n; } }
            finally { try { in.close(); } catch (Throwable ignored) { } }
            return new String(b, "UTF-8").trim();
        } catch (Throwable t) {
            return "";
        }
    }

    private static void writeVersion(Context ctx, String value) throws IOException {
        File stage = File.createTempFile("version-", ".tmp", dir(ctx));
        try {
            try (FileOutputStream out = new FileOutputStream(stage)) {
                out.write(value.getBytes("UTF-8"));
            }
            replaceAtomically(stage, versionFile(ctx));
        } finally { stage.delete(); }
    }

    /** Import only after the normal model reader accepts the entire staged file. */
    public static synchronized LocalTuner.Model importFrom(Context ctx, InputStream in) throws IOException {
        File stage = File.createTempFile("britune-import-", ".tmp", dir(ctx));
        try {
            try (FileOutputStream out = new FileOutputStream(stage)) {
                ModelArtifact.copyBounded(in, out, LocalTuner.MAX_MODEL_BYTES, null);
                out.getFD().sync();
            }
            LocalTuner.Model model = LocalTuner.load(stage);
            if (!briTuneShape(model)) throw new IOException("不支持此调音模型结构：支持 BriTune BRTN v3 (88-256-128-13) 与 v4 (128-256-128-16) BRTN 权重文件");
            install(ctx, stage, "imported", model);
            return model;
        } finally { stage.delete(); }
    }

    /** Exactly the two architectures accepted by BriTune ModelStore.importCustom. */
    public static boolean briTuneShape(LocalTuner.Model m) { return LocalTuner.isBriTuneModel(m); }

    /**
     * Serializes the currently active model as the same BRTN little-endian float32 layout
     * BriTune imports. The bytes are written to a staging file and read back through the real
     * loader before any user-selected export destination receives them.
     */
    public static synchronized byte[] exportBytes(Context ctx) throws IOException {
        LocalTuner.Model model = load(ctx);
        if (!briTuneShape(model)) throw new IOException("当前模型不是 BriTune 支持的 v3/v4 BRTN 结构");
        File stage = File.createTempFile("britune-export-", ".bin", ctx.getCacheDir());
        try {
            LocalTuner.save(model, stage);
            LocalTuner.Model back = LocalTuner.load(stage);
            if (!briTuneShape(back) || back.inDim != model.inDim || back.outDim != model.outDim)
                throw new IOException("导出校验失败：重读模型结构不一致");
            long len = stage.length();
            if (len <= 24 || len > LocalTuner.MAX_MODEL_BYTES) throw new IOException("导出模型大小异常");
            byte[] data = new byte[(int) len];
            try (FileInputStream in = new FileInputStream(stage)) {
                int off = 0;
                while (off < data.length) {
                    int n = in.read(data, off, data.length - off);
                    if (n <= 0) break;
                    off += n;
                }
                if (off != data.length) throw new IOException("导出回读不完整");
            }
            return data;
        } finally { stage.delete(); }
    }

    // Same-directory rename is atomic on Android, including over an existing file.
    // Never delete the installed model or copy directly over it to recover from an I/O error.
    private static void replaceAtomically(File stage, File target) throws IOException {
        try { Os.rename(stage.getAbsolutePath(), target.getAbsolutePath()); }
        catch (ErrnoException e) { throw new IOException("无法替换模型文件", e); }
    }

    /** Called under the LocalModelStore class lock with a verified staged artifact. */
    private static void install(Context ctx, File stage, String version, LocalTuner.Model model) throws IOException {
        File target = file(ctx);
        File user = userFile(ctx);
        boolean changesBase = !target.isFile() || target.length() != stage.length()
                || !ModelArtifact.digest(target).equals(ModelArtifact.digest(stage));
        // A manual import explicitly selects the chosen weights. A repository refresh of
        // identical bytes, in contrast, should leave the current learned model active.
        // If installation fails, restore the previous user selection.
        File oldUser = null;
        if ((changesBase || "imported".equals(version)) && user.isFile()) {
            oldUser = File.createTempFile("britune-user-", ".bak", dir(ctx));
            try { replaceAtomically(user, oldUser); }
            catch (IOException e) { oldUser.delete(); throw e; }
        }
        try { replaceAtomically(stage, target); }
        catch (IOException e) {
            if (oldUser != null) {
                try { replaceAtomically(oldUser, user); }
                catch (IOException restoreError) { e.addSuppressed(restoreError); cached = null; }
            }
            throw e;
        }
        if (oldUser != null) android.util.Log.i("BriVoice-model", "Previous weights kept as " + oldUser.getName());
        installGeneration++;
        cached = user.isFile() ? null : model;
        cachedUser = false;
        try { writeVersion(ctx, version); }
        catch (IOException e) {
            versionFile(ctx).delete();
            android.util.Log.w("BriVoice-model", "Model installed but version marker could not be written", e);
        }
    }

    /** weights retrained on-device by {@link SelfLearn}; preferred over the shipped file */
    public static File userFile(Context ctx) { return SelfLearn.userModelFile(ctx); }

    public static boolean installed(Context ctx) {
        return file(ctx).length() > 1024 || userFile(ctx).length() > 1024;
    }

    public static boolean selfTrained(Context ctx) { return userFile(ctx).length() > 1024; }

    /**
     * Loads the on-disk model once and keeps it for the rest of the session. The self-learning file
     * wins when it exists, so the app keeps using what the user taught it.
     */
    public static synchronized LocalTuner.Model load(Context ctx) throws IOException {
        if (cached != null) return cached;
        File u = userFile(ctx);
        if (u.exists() && u.length() > 1024) {
            try {
                cached = LocalTuner.load(u);
                cachedUser = true;
                return cached;
            } catch (IOException e) {
                // Keep the original file for recovery, but do not let it block the base model.
                android.util.Log.w("BriVoice-model", "Ignoring unreadable user model", e);
            }
        }
        File f = file(ctx);
        if (!f.exists()) throw new IOException("本地调音模型还没下载");
        cached = LocalTuner.load(f);
        cachedUser = false;
        return cached;
    }

    /** throws the retrained weights away and goes back to the shipped model */
    public static synchronized void dropUser(Context ctx) {
        userFile(ctx).delete();
        forget();
    }

    public static synchronized void forget() { cached = null; cachedUser = false; }

    public static synchronized String installedInfo(Context ctx) {
        File f = file(ctx);
        LocalTuner.Model m = null;
        try { m = load(ctx); } catch (Throwable ignored) { }
        int self = SelfLearn.count(SelfLearn.dataFile(ctx, m), m);
        String base = f.exists()
                ? String.format(java.util.Locale.US, "%.1f KB", f.length() / 1024.0) : "未下载";
        if (m != null && cachedUser)
            return base + " · 自学习模型（" + self + " 条样本）";
        if (self > 0) return base + " · 待重新训练（" + self + " 条样本）";
        return base;
    }

    public static synchronized void delete(Context ctx) {
        installGeneration++;
        file(ctx).delete();
        versionFile(ctx).delete();
        userFile(ctx).delete();
        SelfLearn.clearAll(ctx);
        forget();
    }

    /**
     * Makes sure the weights are on disk. Runs on a worker thread; callbacks arrive there too.
     *
     * @param force re-download even when a file looks present
     */
    public static void ensure(final Context ctx, final boolean force, final Cb cb) {
        new Thread(new Runnable() {
            public void run() {
                LocalTuner.Model model;
                try {
                    synchronized (UPDATE_LOCK) { model = ensureOnWorker(ctx, force, cb); }
                } catch (Exception e) {
                    cb.done(null, e.getMessage() == null ? e.toString() : e.getMessage());
                    return;
                }
                cb.done(model, null);
            }
        }, "local-model").start();
    }

    private static LocalTuner.Model ensureOnWorker(Context ctx, boolean force, Cb cb) throws IOException {
        final long generation;
        final String previous;
        synchronized (LocalModelStore.class) {
            previous = storedVersion(ctx);
            generation = installGeneration;
            if (!force && "imported".equals(previous) && installed(ctx)) {
                LocalTuner.Model selected = load(ctx);
                cb.progress(1000, "已就绪");
                return selected;
            }
        }
        File stage = null;
        try {
            cb.progress(0, "读取模型清单");
            ModelArtifact e = ModelArtifact.parse(fetch(MANIFEST_URL));
            if (!force && e.version.equals(previous)) {
                try {
                    e.verify(file(ctx));
                    LocalTuner.Model selected = load(ctx);
                    cb.progress(1000, "已就绪");
                    return selected;
                } catch (IOException ignored) { /* repair a missing or unreadable local file */ }
            }
            stage = File.createTempFile("britune-download-", ".tmp", dir(ctx));
            cb.progress(20, "下载 " + e.name);
            download(e, stage, cb);
            LocalTuner.Model model = e.verify(stage);
            synchronized (LocalModelStore.class) {
                if (generation != installGeneration) throw new IOException("下载期间模型已变更，请重新检查更新");
                install(ctx, stage, e.version, model);
                model = load(ctx);
            }
            cb.progress(1000, "已就绪");
            return model;
        } catch (IOException failure) {
            if (!force && installed(ctx)) {
                try {
                    LocalTuner.Model fallback = load(ctx);
                    cb.progress(1000, "仓库更新不可用，继续使用本地模型");
                    return fallback;
                } catch (IOException ignored) { /* report the original update error */ }
            }
            throw failure;
        } finally { if (stage != null) stage.delete(); }
    }

    /** progress in per-mille, used by the blocking variant below */
    public interface P { void onProgress(int permille, String stage); }

    /**
     * Blocking variant for a worker thread that wants the model before it can start; downloads it
     * when missing.
     */
    public static LocalTuner.Model ensureBlocking(final Context ctx, final P pg) throws Exception {
        final java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        final LocalTuner.Model[] out = new LocalTuner.Model[1];
        final String[] err = new String[1];
        ensure(ctx, false, new Cb() {
            public void progress(int permille, String stage) {
                if (pg != null) pg.onProgress(permille, stage);
            }
            public void done(LocalTuner.Model model, String error) {
                out[0] = model;
                err[0] = error;
                latch.countDown();
            }
        });
        if (!latch.await(150, TimeUnit.SECONDS)) throw new IOException("模型下载超时");
        if (out[0] == null)
            throw new IOException(err[0] == null ? "模型下载超时" : err[0]);
        return out[0];
    }

    private static void download(ModelArtifact e, File out, Cb cb) throws IOException {
        HttpURLConnection c = openResponse(e.url);
        try {
            int declared = c.getContentLength();
            if (declared >= 0 && declared != e.size) throw new IOException("下载大小与清单不符");
            try (InputStream in = c.getInputStream(); FileOutputStream stream = new FileOutputStream(out)) {
                long got = ModelArtifact.copyBounded(in, stream, e.size,
                        count -> cb.progress(20 + (int) (count * 960L / e.size), "下载模型"));
                if (got != e.size) throw new IOException("模型下载不完整");
                stream.getFD().sync();
            }
        } finally { c.disconnect(); }
    }

    private static String fetch(String url) throws IOException {
        HttpURLConnection c = openResponse(url);
        try (InputStream in = c.getInputStream();
             java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream()) {
            ModelArtifact.copyBounded(in, out, ModelArtifact.MAX_MANIFEST_BYTES, null);
            return out.toString("UTF-8");
        } finally { c.disconnect(); }
    }

    private static HttpURLConnection openResponse(String address) throws IOException {
        URL url = new URL(address);
        for (int redirects = 0; redirects <= 4; redirects++) {
            ModelArtifact.requireHttps(url.toString());
            HttpURLConnection c = (HttpURLConnection) url.openConnection();
            c.setConnectTimeout(CONNECT_TIMEOUT);
            c.setReadTimeout(READ_TIMEOUT);
            c.setInstanceFollowRedirects(false);
            c.setUseCaches(false);
            c.setRequestProperty("User-Agent", "BriVoice-model");
            c.setRequestProperty("Accept-Encoding", "identity");
            c.setRequestProperty("Cache-Control", "no-cache");
            boolean keep = false;
            try {
                int code = c.getResponseCode();
                if (code == 200) { keep = true; return c; }
                if (code != 301 && code != 302 && code != 303 && code != 307 && code != 308)
                    throw new IOException("模型仓库 HTTP " + code);
                String next = c.getHeaderField("Location");
                if (next == null || next.isEmpty()) throw new IOException("模型仓库重定向缺少地址");
                url = new URL(url, next);
            } finally { if (!keep) c.disconnect(); }
        }
        throw new IOException("模型仓库重定向次数过多");
    }
}
