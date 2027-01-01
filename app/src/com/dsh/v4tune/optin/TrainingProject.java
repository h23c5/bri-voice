package com.dsh.v4tune.optin;

import com.dsh.v4tune.model.ControlCurve;
import com.dsh.v4tune.model.Note;
import com.dsh.v4tune.model.Part;
import com.dsh.v4tune.model.Song;
import com.dsh.v4tune.model.Track;
import com.dsh.v4tune.model.Voice;

import com.dsh.v4tune.ai.Json;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * The opt-in training project: a deliberately separate JSON schema that carries only
 * tracks, notes (pitch/duration/lyric/phoneme) and tuning curves. It is not an editable BriVoice project. The same intake and Studio reader
 * as BriTune consume it: format/schema/field names are intentionally identical.
 */
public final class TrainingProject {
    public static final String FORMAT = "britune-training-project";
    public static final int SCHEMA_VERSION = 1;
    public static final int MAX_TRACKS = 64;
    public static final int MAX_NOTES = 200000;
    public static final int MAX_POINTS = 2000000;

    private TrainingProject() { }

    public static final class LoadedTrack {
        public int index;
        public String label = "";
        public String singer = "";
        public final List<Note> notes = new ArrayList<Note>();
        public final LinkedHashMap<String, ControlCurve> curves = new LinkedHashMap<String, ControlCurve>();
    }

    public static final class Loaded {
        public String sampleId = "";
        public String appVersion = "";
        public long createdAt;
        public double tempoBpm = 120.0;
        public int numerator = 4, denominator = 4;
        public String program = "";
        public final List<LoadedTrack> tracks = new ArrayList<LoadedTrack>();

        public int noteCount() {
            int n = 0;
            for (LoadedTrack t : tracks) n += t.notes.size();
            return n;
        }
        public int curvePointCount() {
            int n = 0;
            for (LoadedTrack t : tracks) for (ControlCurve c : t.curves.values()) n += c.pts.size();
            return n;
        }
    }

    /** true when the first few KB carry our format marker (used by Studio file pickers and guards). */
    public static boolean looksLikeTrainingJson(String text) {
        if (text == null || text.length() == 0) return false;
        String head = text.length() > 4096 ? text.substring(0, 4096) : text;
        return head.contains("\"format\"") && head.contains(FORMAT);
    }

    public static boolean isTrainingFile(File f) {
        if (f == null || !f.isFile()) return false;
        try {
            byte[] b = readAll(f);
            int n = Math.min(b.length, 4096);
            return looksLikeTrainingJson(new String(b, 0, n, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return false;
        }
    }

    /** Builds the exact JSON that is uploaded after an accepted export. No paths/names/audio. */
    public static String toJson(Song song, String appVersion, long createdAt, String sampleId) throws Exception {
        if (song == null) throw new IllegalArgumentException("没有可导出的工程");
        double tempo = 120.0;
        if (song.tempos != null && !song.tempos.isEmpty()) tempo = song.tempos.get(0)[1] / 100.0;
        int num = 4, den = 4;
        try {
            int[] ts = song.timeSigAt(0);
            if (ts != null && ts.length >= 3) { if (ts[1] > 0) num = ts[1]; if (ts[2] > 0) den = ts[2]; }
        } catch (Throwable ignored) { }
        StringBuilder b = new StringBuilder(8192);
        b.append("{\n");
        kv(b, "format", Json.quote(FORMAT), false);
        kvRaw(b, "schemaVersion", String.valueOf(SCHEMA_VERSION), false);
        kv(b, "sampleId", Json.quote(sampleId), false);
        kvRaw(b, "createdAt", String.valueOf(createdAt), false);
        kv(b, "appVersion", Json.quote(appVersion), false);
        kv(b, "program", Json.quote("ux-optimization"), false);
        kvRaw(b, "ticksPerQuarter", String.valueOf(Song.DEFAULT_RESOLUTION), false);
        kvRaw(b, "tempoBpm", num(tempo), false);
        b.append("  \"timeSignature\": {\"numerator\":").append(num).append(",\"denominator\":").append(den).append("},\n");
        b.append("  \"privacy\": {\"containsAudio\":false,\"containsPaths\":false,\"containsProjectName\":false,\"containsLyrics\":true},\n");
        b.append("  \"tracks\": [\n");
        int outTrack = 0;
        for (int ti = 0; ti < song.tracks.size(); ti++) {
            Track tr = song.tracks.get(ti);
            if (tr == null || tr.audio) continue;
            List<Note> notes = new ArrayList<Note>();
            LinkedHashMap<String, ControlCurve> curves = new LinkedHashMap<String, ControlCurve>();
            String singer = "";
            for (Part part : tr.parts) {
                if (part == null) continue;
                for (Note n : part.notes) if (n != null) notes.add(n);
                for (Map.Entry<String, ControlCurve> e : part.ctrls.entrySet()) {
                    ControlCurve c = e.getValue();
                    if (c == null || c.pts.isEmpty()) continue;
                    ControlCurve dst = curves.get(e.getKey());
                    if (dst == null) {
                        dst = new ControlCurve(c.def, c.min, c.max);
                        curves.put(e.getKey(), dst);
                    }
                    dst.pts.addAll(c.pts);
                    if (singer.length() == 0 && (part.bs != 0 || part.pc != 0)) {
                        Voice v = song.voice(part.bs, part.pc);
                        if (v != null && v.name != null) singer = v.name;
                    }
                }
                if (singer.length() == 0 && !part.notes.isEmpty()) {
                    Voice v = song.voice(part.bs, part.pc);
                    if (v != null && v.name != null) singer = v.name;
                }
            }
            if (notes.isEmpty()) continue;
            Collections.sort(notes, new Comparator<Note>() {
                public int compare(Note a, Note c) {
                    int k = Long.compare(a.pos, c.pos);
                    return k != 0 ? k : Long.compare(a.dur, c.dur);
                }
            });
            if (outTrack > 0) b.append(",\n");
            b.append("    {\n");
            kvRaw(b, "index", String.valueOf(outTrack), false, 6);
            kv(b, "label", Json.quote("Track " + (outTrack + 1)), false, 6);
            kv(b, "singer", Json.quote(singer), false, 6);
            b.append("      \"notes\": [\n");
            for (int i = 0; i < notes.size(); i++) {
                Note n = notes.get(i);
                b.append("        {\"pos\":").append(n.pos)
                        .append(",\"dur\":").append(n.dur)
                        .append(",\"key\":").append(n.key)
                        .append(",\"vel\":").append(n.vel)
                        .append(",\"lyric\":").append(Json.quote(n.lyric == null ? "" : n.lyric))
                        .append(",\"phoneme\":").append(Json.quote(n.phoneme == null ? "" : n.phoneme)).append("}");
                if (i + 1 < notes.size()) b.append(",");
                b.append("\n");
            }
            b.append("      ],\n      \"curves\": {");
            boolean firstCurve = true;
            for (Map.Entry<String, ControlCurve> e : curves.entrySet()) {
                ControlCurve c = e.getValue();
                if (c.pts.isEmpty()) continue;
                Collections.sort(c.pts, new Comparator<ControlCurve.P>() {
                    public int compare(ControlCurve.P a, ControlCurve.P d) { return Long.compare(a.t, d.t); }
                });
                if (!firstCurve) b.append(",");
                firstCurve = false;
                b.append("\n        ").append(Json.quote(e.getKey())).append(": {\"default\":").append(num(c.def))
                        .append(",\"min\":").append(num(c.min)).append(",\"max\":").append(num(c.max)).append(",\"points\":[");
                for (int i = 0; i < c.pts.size(); i++) {
                    ControlCurve.P pt = c.pts.get(i);
                    if (i > 0) b.append(",");
                    b.append("[").append(pt.t).append(",").append(num(pt.v)).append("]");
                }
                b.append("]}");
            }
            if (!firstCurve) b.append("\n      ");
            b.append("}\n    }");
            outTrack++;
        }
        b.append("\n  ]\n}\n");
        return b.toString();
    }

    private static void kv(StringBuilder b, String k, String raw, boolean comma) { kv(b, k, raw, comma, 2); }
    private static void kv(StringBuilder b, String k, String raw, boolean comma, int indent) {
        for (int i = 0; i < indent; i++) b.append(' ');
        b.append('"').append(k).append("\": ").append(raw).append(",");
        b.append("\n");
    }
    private static void kvRaw(StringBuilder b, String k, String raw, boolean comma) { kv(b, k, raw, comma, 2); }
    private static void kvRaw(StringBuilder b, String k, String raw, boolean comma, int indent) { kv(b, k, raw, comma, indent); }
    private static String num(double v) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "0";
        if (v == 0.0) return "0.0";
        String s = String.format(Locale.US, "%.6f", v);
        while (s.endsWith("0")) s = s.substring(0, s.length() - 1);
        if (s.endsWith(".")) s += "0";
        return s;
    }

    /** Parses and validates a training project. Throws with a human-readable reason on anything else. */
    @SuppressWarnings("unchecked")
    public static Loaded parse(String json) throws Exception {
        if (json == null || json.trim().length() == 0) throw new IOException("训练工程为空");
        Object parsed;
        try { parsed = Json.parse(json); } catch (Throwable t) { throw new IOException("不是有效的 JSON：" + t.getMessage()); }
        Map<String, Object> root = Json.asMap(parsed);
        if (root == null) throw new IOException("训练工程顶层必须是对象");
        if (!FORMAT.equals(Json.str(root, "format", "")))
            throw new IOException("不是 BriTune 训练工程（format 必须是 " + FORMAT + "）");
        if ((int) Json.num(root, "schemaVersion", 0) != SCHEMA_VERSION)
            throw new IOException("不支持的训练工程版本");
        Loaded l = new Loaded();
        l.sampleId = Json.str(root, "sampleId", "");
        if (l.sampleId.length() == 0 || l.sampleId.length() > 128) throw new IOException("sampleId 无效");
        l.appVersion = Json.str(root, "appVersion", "");
        l.createdAt = (long) Json.num(root, "createdAt", 0);
        l.program = Json.str(root, "program", "");
        l.tempoBpm = Json.num(root, "tempoBpm", 120.0);
        if (!(l.tempoBpm >= 20 && l.tempoBpm <= 400)) throw new IOException("tempoBpm 超出范围");
        Map<String, Object> ts = Json.asMap(root.get("timeSignature"));
        if (ts != null) {
            l.numerator = (int) Json.num(ts, "numerator", 4);
            l.denominator = (int) Json.num(ts, "denominator", 4);
        }
        if (l.numerator < 1 || l.numerator > 32 || l.denominator < 1 || l.denominator > 32) throw new IOException("拍号无效");
        List<Object> tracks = Json.asList(root.get("tracks"));
        if (tracks == null || tracks.isEmpty()) throw new IOException("训练工程没有音轨");
        if (tracks.size() > MAX_TRACKS) throw new IOException("音轨数量过多");
        int totalNotes = 0, totalPoints = 0;
        for (int ti = 0; ti < tracks.size(); ti++) {
            Map<String, Object> tm = Json.asMap(tracks.get(ti));
            if (tm == null) throw new IOException("音轨不是对象");
            LoadedTrack lt = new LoadedTrack();
            lt.index = ti;
            lt.label = Json.str(tm, "label", "Track " + (ti + 1));
            lt.singer = Json.str(tm, "singer", "");
            List<Object> notes = Json.asList(tm.get("notes"));
            if (notes == null) throw new IOException("音轨缺少 notes");
            if (notes.size() > MAX_NOTES || totalNotes + notes.size() > MAX_NOTES) throw new IOException("音符数量过多");
            for (Object no : notes) {
                Map<String, Object> nm = Json.asMap(no);
                if (nm == null) throw new IOException("音符不是对象");
                Note n = new Note();
                n.pos = (long) Json.num(nm, "pos", -1);
                n.dur = (long) Json.num(nm, "dur", -1);
                n.key = (int) Json.num(nm, "key", -1);
                n.vel = (int) Json.num(nm, "vel", 64);
                if (n.pos < 0 || n.dur <= 0 || n.dur > 2000000000L || n.key < 0 || n.key > 127)
                    throw new IOException("音符范围无效（pos/dur/key）");
                if (n.vel < 0 || n.vel > 127) throw new IOException("音符力度超出 0..127");
                n.lyric = Json.str(nm, "lyric", "");
                n.phoneme = Json.str(nm, "phoneme", "");
                if (n.lyric.length() > 256 || n.phoneme.length() > 256) throw new IOException("歌词或音素过长");
                lt.notes.add(n);
            }
            Collections.sort(lt.notes, new Comparator<Note>() {
                public int compare(Note a, Note c) {
                    int k = Long.compare(a.pos, c.pos);
                    return k != 0 ? k : Long.compare(a.dur, c.dur);
                }
            });
            totalNotes += lt.notes.size();
            Map<String, Object> curves = Json.asMap(tm.get("curves"));
            if (curves != null) {
                for (Map.Entry<String, Object> ce : curves.entrySet()) {
                    String id = ce.getKey();
                    if (id == null || id.length() == 0 || id.length() > 32) throw new IOException("参数名无效");
                    Map<String, Object> cm = Json.asMap(ce.getValue());
                    if (cm == null) throw new IOException("参数 " + id + " 不是对象");
                    double def = Json.num(cm, "default", 64), min = Json.num(cm, "min", 0), max = Json.num(cm, "max", 127);
                    if (Double.isNaN(def) || Double.isInfinite(def) || Double.isNaN(min) || Double.isInfinite(min) || Double.isNaN(max) || Double.isInfinite(max) || min > max)
                        throw new IOException("参数 " + id + " 的范围无效");
                    ControlCurve c = new ControlCurve(def, min, max);
                    List<Object> pts = Json.asList(cm.get("points"));
                    if (pts == null) throw new IOException("参数 " + id + " 缺少 points");
                    if (totalPoints + pts.size() > MAX_POINTS) throw new IOException("曲线点数量过多");
                    for (Object po : pts) {
                        List<Object> pair = Json.asList(po);
                        if (pair == null || pair.size() != 2) throw new IOException("参数 " + id + " 的点必须是 [tick,value]");
                        double t = ((Number) pair.get(0)).doubleValue(), v = ((Number) pair.get(1)).doubleValue();
                        if (Double.isNaN(t) || Double.isInfinite(t) || Double.isNaN(v) || Double.isInfinite(v) || t < 0 || t != Math.floor(t) || t > 2000000000L)
                            throw new IOException("参数 " + id + " 的曲线点无效");
                        double cv = Math.max(min, Math.min(max, v));
                        c.putRaw((long) t, cv);
                    }
                    totalPoints += c.pts.size();
                    lt.curves.put(id, c);
                }
            }
            l.tracks.add(lt);
        }
        if (l.noteCount() == 0) throw new IOException("训练工程没有音符");
        return l;
    }

    public static Loaded parse(File f) throws Exception {
        return parse(new String(readAll(f), StandardCharsets.UTF_8));
    }

    private static byte[] readAll(File f) throws IOException {
        if (f == null || !f.isFile()) throw new IOException("文件不存在");
        if (f.length() > 64L * 1024 * 1024) throw new IOException("文件过大");
        byte[] b = new byte[(int) f.length()];
        FileInputStream in = new FileInputStream(f);
        try {
            int off = 0;
            while (off < b.length) {
                int n = in.read(b, off, b.length - off);
                if (n <= 0) break;
                off += n;
            }
            if (off != b.length) throw new IOException("读取不完整");
        } finally { try { in.close(); } catch (Throwable ignored) { } }
        return b;
    }
}
