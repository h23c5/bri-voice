package com.dsh.v4tune.synth;

import com.dsh.v4tune.model.ControlCurve;
import com.dsh.v4tune.model.Note;
import com.dsh.v4tune.model.Part;
import com.dsh.v4tune.model.Song;
import com.dsh.v4tune.model.TimeUtil;
import com.dsh.v4tune.phoneme.ChineseG2P;
import com.dsh.v4tune.phoneme.JapaneseG2P;
import com.dsh.v4tune.phoneme.PhonemeDef;
import com.dsh.v4tune.phoneme.PhonemeTable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;

/**
 * Offline singing synthesizer: score -> PCM.
 *
 * Signal path per sample: glottal source + aspiration noise -> Klatt cascade formant
 * filter (+ parallel fricative branch) -> amplitude envelope -> master gain.
 */
public class Renderer {

    public static class Cfg {
        public int sampleRate = 44100;
        public double masterGain = 0.85;
        public boolean breathSounds = true;
        public double tailSec = 0.25;
        /**
         * Post-render check: score every vowel segment against the voicebank's own
         * measurements and re-render the ones that fall below {@link #confidenceFloor}
         * with the sample-faithful path, keeping whichever version scores higher.
         * Only packs that carry measured harmonic bands are verified.
         */
        public boolean verifyPronunciation = true;
        /** below this score (0..1) a segment is regenerated */
        public double confidenceFloor = 0.85;
        /** true = follow the stored measured band only; no glide / synthetic envelope */
        public boolean sampleFaithful = false;
        /** White-flow aspiration band-limit for the physical vocal folds (0 bypasses aspiration). */
        public double stickAspirationScale = 1.0;
        public double stickAspirationCutoffHz = 0.0;
        public boolean stickAspirationPost = false;
        public double stickAspirationPostGain = 0.10;
    }

    /** resolved phoneme segment inside the output buffer */
    static class Seg {
        int s0, s1;
        /** this segment starts right after the previous note: no fresh attack */
        boolean legatoIn;
        /** the next note starts right after this one: no long release */
        boolean legatoOut;
        PhonemeDef ph;
        boolean vowel;
    }

    static final double CTRL_MS = 1.0;
    /** level trim for the measured-harmonic path (see HarmonicVoice.TARGET_RMS) */
    static final double HARMONIC_GAIN = 0.20;
    /** Keep most of BriStick's physical fold source, borrowing just enough of the singer's take. */
    private static final double STICK_REFERENCE_MIX = 0.18;
    /** level of the measured-noise path, matched to the formant path it replaces */
    // Conservative level: the measured path follows the formant path's RMS, but its spectrum is much
    // brighter (a real /s/ lives at 5-8 kHz) and at parity it reads as a hiss in front of the note.
    static final float NS_GAIN = 0.55f;
    /**
     * Frame-sequence synthesis (real measured frames concatenated by overlap-add) instead of the
     * single-period table of {@link HarmonicVoice}. Off falls back to the older path, so the two can
     * be compared on the device.
     */
    public static boolean frameSequence = false;

    /** web-style fast mode: skip the measured harmonic/noise paths and sing with the formant model only */
    public static boolean webSynth = false;
    /** 0 = bank timbre, 1 = bright, 2 = soft, 3 = whisper (web presets) */
    public static int voiceColor = 0;
    /** level of the frame path, matched to the harmonic table path it replaces */
    static final double FRAME_GAIN = 0.18;   // measured: matches the table path level   // measured: matches the table path level
    /**
     * Diagnostic switch: when false, unvoiced consonants fall back to the generic formant-filtered
     * noise they used before the measured spectra were applied. Used by the A/B measurements in
     * tools/render_test and handy when tuning.
     */
    public static boolean measuredNoise = false;
    /** level trim for the measured fricative path: the settings slider scales it (1.0 = 100%) */
    public static float noiseGain = 1.0f;

    /**
     * Diagnostic only: the segment map of the last render ("sym:type:s0-s1|..."), so a probe can
     * name the phoneme that was active at a transient. Never read by the synth itself.
     */
    static boolean GLIDE_LOGGED = false;

    /** diagnostic: how many control blocks have gone through the diphthong glide */
    public static volatile long glideHits = 0;
    /** diagnostic: which glide rime was last seen, empty when none */
    public static volatile String lastGlideSym = "";

    public static volatile String lastSegMap = "";

    /** diagnostics for the pronunciation check: lowest score, floor, regenerated segments */
    public static volatile double lastMinConfidence = 1.0;
    public static volatile int lastRegenerated = 0;
    public static volatile double lastConfidenceFloor = 0.85;
    public static volatile String lastScoreMap = "";
    /** scores of the first pass, before any segment was regenerated */
    public static volatile String lastScoreMapBefore = "";
    /** the segment list of the last pass, so the confidence check can address the same spans */
    static volatile ArrayList<Seg> lastSegs = null;
    /** per-syllable score = exp(-mean|dB| / this); calibrated on faithful renders */
    static final double SCORE_DB = 4.0;

    static double clamp(double v, double a, double b) { return v < a ? a : (v > b ? b : v); }

    static double param(Part p, String id, long tick, double dflt) {
        ControlCurve c = p.ctrlOrNull(id);
        if (c == null || c.isEmpty()) return dflt;
        return c.valueAt(tick);
    }

    // ------------------------------------------------------------------ entry

    public static float[] renderPart(Song song, Part part, VoiceModel vm, Cfg cfg) {
        return renderPart(song, part, vm, cfg, Integer.MAX_VALUE);
    }

    /**
     * Renders the part up to {@code limitFrames}. The synthesis always starts at frame 0 so every
     * filter and envelope sees the same history as a full render; only the work past the limit is
     * skipped. This is what lets playback start after the first second instead of the whole song.
     */
    /** Copies one segment from {@code src}, crossfading 3 ms at both edges. */
    static void splice(float[] dst, float[] src, int s0, int s1, int fs) {
        int n = Math.min(Math.min(s1, dst.length), src.length);
        if (s0 < 0) s0 = 0;
        int fade = Math.max(1, (int) (0.003 * fs));
        for (int i = s0; i < n; i++) {
            double w = 1.0;
            if (i - s0 < fade) w = (i - s0) / (double) fade;
            else if (n - i < fade) w = (n - 1 - i) / (double) fade;
            if (w < 0) w = 0;
            dst[i] = (float) (dst[i] * (1.0 - w) + src[i] * w);
        }
    }

    /**
     * Renders the part and, when the voicebank carries measured bands, checks every sung vowel
     * against the sample it was trained from.
     *
     * <p>The check is a two-pass A/B. Pass A is the normal render. Pass B is the same part with
     * {@link Cfg#sampleFaithful}, i.e. the stored measurements only - no glide, no synthetic
     * envelope - which is what this pack's samples sound like through this engine. Both passes
     * are scored against the pack's own bands (mean shape error after removing level and tilt,
     * mapped to 0..1). The per-segment confidence is {@code scoreA / scoreB}: 1.0 means the
     * rendered syllable is as close to the recording as the sample-driven path gets, and the
     * floor drops the enhanced take for that span when it drifts away. A low raw score on both
     * passes means the stored band itself is the problem, and the segment is reported as
     * unrepairable instead of being silently re-rendered.</p>
     */
    public static float[] renderPart(Song song, Part part, VoiceModel vm, Cfg cfg, int limitFrames) {
        float[] a = renderPass(song, part, vm, cfg, limitFrames);
        ArrayList<Seg> segs = lastSegs;
        lastRegenerated = 0;
        lastMinConfidence = 1.0;
        lastRepaired = 0;
        lastUnrepairable = 0;
        lastConfidenceFloor = cfg.confidenceFloor;
        lastScoreMap = "";
        lastDiffMap = "";
        lastScoreMapBefore = "";
        if (!cfg.verifyPronunciation || segs == null || segs.isEmpty()) return a;
        if (vm.harmonics == null || vm.harmonics.isEmpty()) return a;
        setScale(vm.formantScale);
        final int fs = cfg.sampleRate;
        double[] scoreA = new double[segs.size()];
        boolean anyScored = false;
        boolean enhanced = vm.neuralEnabled;
        for (int i = 0; i < segs.size(); i++) {
            scoreA[i] = segScore(a, segs.get(i), vm, fs);
            if (scoreA[i] >= 0) anyScored = true;
            if (segs.get(i).ph != null && segs.get(i).ph.glideTo != null) enhanced = true;
        }
        // Only a part where the enhancement actually does something is worth the second render:
        // a plain part renders identically in both modes, so the check would cost 2x for nothing.
        if (!anyScored || !enhanced) return a;
        // pass B: the same song with the measured bands only = this pack's sample reference
        boolean saved = cfg.sampleFaithful;
        cfg.sampleFaithful = true;
        float[] b;
        try { b = renderPass(song, part, vm, cfg, limitFrames); }
        finally { cfg.sampleFaithful = saved; }
        ArrayList<Seg> segsB = lastSegs;
        if (segsB == null || segsB.size() != segs.size()) return a;
        double[] conf = new double[segs.size()];
        StringBuilder sm = new StringBuilder(), dm = new StringBuilder();
        for (int i = 0; i < segs.size(); i++) {
            Seg sg = segs.get(i);
            if (scoreA[i] < 0) { conf[i] = -1; continue; }
            double ref = segScore(b, sg, vm, fs);
            conf[i] = (ref > 0.05) ? clamp(scoreA[i] / ref, 0, 1) : scoreA[i];
            if (sm.length() > 0) sm.append('|');
            sm.append(sg.ph.sym).append(':').append(String.format(java.util.Locale.US, "%.3f", conf[i]));
            if (dm.length() > 0) dm.append('|');
            dm.append(sg.ph.sym).append(':')
              .append(String.format(java.util.Locale.US, "%.3f", scoreA[i])).append('/')
              .append(String.format(java.util.Locale.US, "%.3f", ref));
        }
        lastScoreMap = sm.toString();
        lastDiffMap = dm.toString();
        for (int i = 0; i < segs.size(); i++) {
            if (conf[i] < 0) continue;
            lastMinConfidence = Math.min(lastMinConfidence, conf[i]);
            if (conf[i] >= cfg.confidenceFloor) continue;
            Seg sg = segs.get(i);
            if (scoreA[i] < 0.30) {
                // both takes are far from the stored band: the sample itself does not carry this
                // syllable, and re-rendering cannot invent it. Report instead of faking a fix.
                lastUnrepairable++;
                continue;
            }
            splice(a, b, sg.s0, sg.s1, fs);
            lastRegenerated++;
            conf[i] = 1.0;
        }
        lastRepaired = lastRegenerated;
        lastScoreMap = sm.toString();
        return a;
    }

    /** diagnostic: mean |dB| distance per scored segment, as sym:dB */
    public static volatile String lastDiffMap = "";
    /** diagnostic: fraction of output samples where the measured-harmonic path dominates */
    public static volatile double lastHarmonicFraction = 0.0;
    /** segments replaced by the sample-faithful take */
    public static volatile int lastRepaired = 0;
    /** segments whose stored sample is itself too far from either take to repair */
    public static volatile int lastUnrepairable = 0;

    /**
     * Confidence that a rendered vowel still sounds like the voicebank's own measurement of
     * it. Both sides are sampled at the harmonics of the local f0 (the pack's curves are
     * harmonic magnitudes, so sampling between harmonics would just read the noise floor) and
     * compared after normalising each to its own peak. A glide rime is compared twice: the
     * first window against the onset vowel's band, the last window against the off-glide
     * vowel's band - that is the trajectory the rime is supposed to follow.
     *
     * @return 0..1, or -1 when the pack carries no measurement for this symbol
     */
    static double segScore(float[] x, Seg sg, VoiceModel vm, int fs) { return segScore(x, sg, vm, fs, null); }

    static double segScore(float[] x, Seg sg, VoiceModel vm, int fs, double[] diffOut) {
        PhonemeDef ph = sg.ph;
        if (ph == null) return -1;
        if (ph.type != PhonemeDef.T_VOWEL && ph.type != PhonemeDef.T_GLIDE) { skip(ph.sym, "type"); return -1; }
        VoiceModel.HarmonicBand[] own = vm.harmonics.get(ph.sym);
        boolean glides = ph.glideTo != null && ph.glideFrom != null;
        if (own == null && glides && (vm.bandFor(ph.glideFrom, 220, 0.5) == null
                || vm.bandFor(ph.glideTo, 220, 0.5) == null)) { skip(ph.sym, "endpoint"); return -1; }
        // a glide rime may have no stored band of its own: the two endpoint vowels are the
        // sample it has to match, so require those instead
        if (own == null && !glides) { skip(ph.sym, "noband"); return -1; }
        if (sg.s1 - sg.s0 < fs / 25) return -1;
        double[] grid = vm.harmonicFreqs;
        double d;
        int n = 0;
        if (glides) {
            VoiceModel.HarmonicBand from = vm.bandFor(ph.glideFrom, 220, 0.5);
            VoiceModel.HarmonicBand to = vm.bandFor(ph.glideTo, 220, 0.5);
            VoiceModel.HarmonicBand fb = from != null ? from : (own != null ? own[own.length / 2] : null);
            VoiceModel.HarmonicBand tb = to != null ? to : (own != null ? own[own.length / 2] : null);
            if (fb == null || tb == null) { skip(ph.sym, "fb"); return -1; }
            double da = harmDist(x, sg, 0.22, fb, 0.22, grid, fs);
            double db = harmDist(x, sg, 0.82, tb, 0.82, grid, fs);
            if (da < 0 && db < 0) { skip(ph.sym, "d" + da + "," + db); return -1; }
            d = (da < 0) ? db : ((db < 0) ? da : 0.5 * da + 0.5 * db);
        } else {
            double da = harmDist(x, sg, 0.25, own[own.length / 2], 0.25, grid, fs);
            double db = harmDist(x, sg, 0.80, own[own.length / 2], 0.80, grid, fs);
            if (da < 0 && db < 0) { skip(ph.sym, "d" + da + "," + db); return -1; }
            d = (da < 0) ? db : ((db < 0) ? da : 0.4 * da + 0.6 * db);
        }
        if (diffOut != null) diffOut[0] = d;
        return clamp(1.0 - d / 20.0, 0.0, 1.0);
    }

    static double goertzel(float[] x, int a, int b, double f, int fs) {
        double w = 2 * Math.PI * f / Math.max(8000, fs), cw = Math.cos(w);
        double s1 = 0, s2 = 0;
        for (int i = a; i < b && i < x.length; i++) {
            double s0 = x[i] + 2 * cw * s1 - s2;
            s2 = s1; s1 = s0;
        }
        return Math.sqrt(Math.max(0, s1 * s1 + s2 * s2 - 2 * cw * s1 * s2)) / Math.max(1, b - a);
    }

    /** mean |dB| between the rendered harmonics of one window and the stored band, both peak-normalised */
    public static volatile String lastSkip = "";

    static void skip(String sym, String why) { lastSkip += sym + ":" + why + "|"; }

    static double vmScale = 1.0;

    static void setScale(double s) { vmScale = s; }

    static double harmDist(float[] x, Seg sg, double centreP,
                           VoiceModel.HarmonicBand band, double pos, double[] grid, int fs) {
        if (band == null || grid == null || grid.length < 4) return -1;
        int len = sg.s1 - sg.s0;
        int wl = Math.min((int) (0.045 * fs), Math.max(1, len - 1));
        int c = sg.s0 + (int) (len * centreP);
        int a = c - wl / 2, b = a + wl;
        if (a < sg.s0) { a = sg.s0; b = a + wl; }
        if (b > sg.s1) { b = sg.s1; a = Math.max(sg.s0, b - wl); }
        if (b > x.length) b = x.length;
        if (b - a < fs / 100) return -1;
        double f0 = estF0(x, a, b, fs);
        if (f0 < 60 || f0 > 500) return -1;
        int K = (int) (4000.0 / f0);
        if (K > 30) K = 30;
        if (K < 6) return -1;
        double[] raw = band.curveAt(pos, new double[grid.length]);
        // the renderer warps every measured envelope by the singer's formantScale before it
        // becomes the harmonic table; comparing with the unwarped curve would report the warp
        // (up to 8 dB at 3 kHz) as a pronunciation error
        if (Math.abs(vmScale - 1.0) > 1e-6)
            raw = warpEnvelope(grid, raw, vmScale, new double[grid.length]);
        double[] bandDb = new double[K];
        double[] sigDb = new double[K];
        for (int k = 0; k < K; k++) {
            double f = (k + 1) * f0;
            double amp = goertzel(x, a, b, f, fs);
            sigDb[k] = 20.0 * Math.log10(amp + 1e-9);
            int i = 0;
            while (i + 1 < grid.length && grid[i + 1] < f) i++;
            if (f <= grid[0]) bandDb[k] = raw[0];
            else if (i + 1 >= grid.length) bandDb[k] = raw[grid.length - 1];
            else {
                double lo = grid[i], hi = grid[i + 1];
                double w = hi > lo ? (f - lo) / (hi - lo) : 0;
                bandDb[k] = raw[i] + (raw[i + 1] - raw[i]) * w;
            }
        }
        double ms = max(sigDb), mb = max(bandDb);
        // Only bins the recording itself puts above its noise floor: a band that is 40 dB
        // below its peak is silence in the sample, and the renderer's aspiration noise
        // legitimately fills it - comparing there would measure the noise, not the vowel.
        double sAcc = 0, bAcc = 0;
        int n = 0;
        for (int k = 0; k < K; k++) {
            double f = (k + 1) * f0;
            if (f < 250 || f > 3500) continue;
            if (bandDb[k] - mb < -30.0) continue;
            sAcc += sigDb[k] - ms;
            bAcc += bandDb[k] - mb;
            n++;
        }
        if (n < 4) return -1;
        double sMean = sAcc / n, bMean = bAcc / n;
        // Fit (and remove) an offset plus a dB/octave tilt: the renderer legitimately applies a
        // BRI tilt above 1 kHz, and the recorded band carries its own mic response. What is
        // left is the SHAPE - where the formants are - which is what "same vowel" means.
        double sx = 0, sy = 0, sxx = 0, sxy = 0;
        for (int k = 0; k < K; k++) {
            double f = (k + 1) * f0;
            if (f < 250 || f > 3500) continue;
            if (bandDb[k] - mb < -30.0) continue;
            double lx = Math.log(f / 1000.0) / Math.log(2.0);
            double y = (sigDb[k] - ms - sMean) - (bandDb[k] - mb - bMean);
            sx += lx; sy += y; sxx += lx * lx; sxy += lx * y;
        }
        double den = n * sxx - sx * sx;
        double slope = den > 1e-9 ? (n * sxy - sx * sy) / den : 0.0;
        double inter = (sy - slope * sx) / n;
        double sum = 0;
        int cnt = 0;
        for (int k = 0; k < K; k++) {
            double f = (k + 1) * f0;
            if (f < 250 || f > 3500) continue;
            if (bandDb[k] - mb < -30.0) continue;
            double lx = Math.log(f / 1000.0) / Math.log(2.0);
            double resid = ((sigDb[k] - ms - sMean) - (bandDb[k] - mb - bMean))
                    - (inter + slope * lx);
            sum += Math.abs(resid);
            cnt++;
        }
        return cnt == 0 ? -1 : sum / cnt;
    }

    static double max(double[] v) {
        double m = -1e9;
        for (double x : v) if (x > m) m = x;
        return m;
    }

    /** autocorrelation f0 of one window: strongest peak in 60..500 Hz */
    static double estF0(float[] x, int a, int b, int fs) {
        int n = Math.min(b - a, fs / 10);
        if (n < 256) return 0;
        int lo = (int) (fs / 400.0), hi = (int) (fs / 70.0);
        if (hi > n / 2) hi = n / 2;
        double best = 0;
        int bestLag = 0;
        for (int lag = lo; lag <= hi; lag++) {
            double s = 0, e1 = 0, e2 = 0;
            for (int i = 0; i + lag < n; i++) {
                double u = x[a + i], v = x[a + i + lag];
                s += u * v; e1 += u * u; e2 += v * v;
            }
            if (e1 < 1e-9 || e2 < 1e-9) continue;
            double c = s / Math.sqrt(e1 * e2);
            if (c > best) { best = c; bestLag = lag; }
        }
        return bestLag > 0 ? (double) fs / bestLag : 0;
    }

    static float[] renderPass(Song song, Part part, VoiceModel vm, Cfg cfg, int limitFrames) {
        final int fs = cfg.sampleRate;
        fallbackSegments = 0;
        // The synthesis writes at ABSOLUTE times: buffer index 0 is song tick 0, and every segment,
        // control-curve lookup and note comparison below works in absolute ticks. Mixing in the part
        // start here (as an earlier version did) shifted the control curves and the pitch read by
        // part.pos, and the caller then shifted the audio by part.pos a second time - long parts
        // started late and everything past the end of the buffer was cut off.
        // The stored duration is only a hint: a part created in the editor (or written by another
        // program) can hold notes past its own dur, and sizing the buffer from dur alone made every
        // write past the end throw ArrayIndexOutOfBoundsException. Cover the notes too.
        long endTick = part.end();                       // part start + declared length
        // Note positions are relative to the part, so part.pos has to be added back. Without it the
        // end was under-reported by exactly part.pos - measured on HUG, where the notes really end
        // at 150.3 s but p.end() only says 142.3 s (pos = 7680 ticks = 8 s), the last eight seconds
        // of every part were never rendered and both playback and WAV export went silent there.
        // Model note ticks are already absolute (the readers add the part offset, the writers
        // subtract it), so adding part.pos again here only allocated extra silent tail frames.
        for (Note nt : part.notes) endTick = Math.max(endTick, nt.end());
        final double partEndSec = TimeUtil.tickToSec(song, endTick);
        // The buffer must cover the absolute end of the part. Note times in a vsqx are absolute
        // ticks (a part's notes can start well after its own pos and the synthesis writes them at
        // that absolute position), so subtracting partStartSec here made every part render exactly
        // part.pos seconds too little. On a project whose parts begin late that cut the tail off
        // completely: measured on HUG (pos = 7680 ticks = 8 s) part 0 rendered 134.5 s of a 142.3 s
        // part, so everything past ~134 s was silent in both playback and WAV export.
        int n = (int) Math.ceil((partEndSec + cfg.tailSec) * fs);
        if (limitFrames > 0 && n > limitFrames) n = limitFrames;
        if (n < 1) n = 1;
        float[] out = new float[n];

        ArrayList<Note> notes = new ArrayList<Note>(part.notes);
        Collections.sort(notes, new Comparator<Note>() {
            public int compare(Note a, Note b) { return Long.compare(a.pos, b.pos); }
        });
        if (notes.isEmpty()) return out;

        ArrayList<Seg> segs = buildSegments(song, part, notes, vm, fs);
        lastSegs = segs;
        if (segs.isEmpty()) return out;
        StringBuilder sm = new StringBuilder();
        for (Seg s : segs) sm.append(s.ph.sym).append(':').append(s.ph.type).append(':')
                .append(s.s0).append('-').append(s.s1).append('|');
        lastSegMap = sm.toString();

        final int ctlStep = Math.max(1, (int) (fs * CTRL_MS / 1000.0));
        final int ctlN = n / ctlStep + 2;
        float[] f0c = new float[ctlN];
        for (int ci = 0; ci < ctlN; ci++) {
            int s = Math.min(n - 1, ci * ctlStep);
            f0c[ci] = (float) pitchHz(song, part, notes, vm, s / (double) fs);
        }

        // BriStick uses the fold-model excitation for the periodic source. Measured singer partials
        // remain available as a quiet timbre reference; the frame engine never replaces the folds.
        final boolean stick = vm.stickBank;
        VoiceSource src = new VoiceSource();
        src.setSampleRate(fs);
        src.reset();
        StickVoice stickSrc = null;
        if (stick) {
            stickSrc = new StickVoice();
            stickSrc.setSampleRate(fs);
            VoiceModel.StickParams sp = (vm.stick != null) ? vm.stick : new VoiceModel.StickParams();
            sp.clampAll();
            stickSrc.setPressure(sp.pressure);
            stickSrc.setTension(sp.tension);
            stickSrc.setMassRatio(sp.massRatio);
            stickSrc.setStiffRatio(sp.stiffRatio);
            stickSrc.setCoupling(sp.coupling);
            stickSrc.setDamping(sp.damp1, sp.damp2);
            stickSrc.setAsymmetry(sp.asymmetry);
            stickSrc.setLeak(sp.leak);
            stickSrc.setBalanceDb(sp.balance);
            stickSrc.setAspiration(cfg.stickAspirationScale, cfg.stickAspirationCutoffHz);
            stickSrc.setAspirationPost(cfg.stickAspirationPost, cfg.stickAspirationPostGain);
            stickSrc.reset();
            android.util.Log.i("V4Tune", "bristick active: " + vm.id + " P=" + sp.pressure);
        }
        FormantFilter ff = new FormantFilter();
        ff.setSampleRate(fs);
        ff.reset();
        // singer-pack vocal tract EQ (measured from the user's own voicebank)
        // Real-voice harmonic source (v4voice packs carrying measured FRM2 spectra): when present it
        // replaces the formant model for voiced phonemes; the formant path keeps running for the
        // unvoiced consonants and the two are cross-faded so nothing clicks.
        HarmonicVoice hv = null;
        // measured spectra for unvoiced consonants: the pack ships the real band levels of every
        // fricative it measured, and they used to be thrown away (the harmonic path only runs for
        // voiced sounds), so /s/ and /x/ both came out as the same generic noise
        NoiseShape ns = null;
        FrameVoice fv = null;
        double nsRmsRef = 0.0, nsRmsNew = 0.0;                       // running levels for the match
        double nsMix = 0.0;                                          // 0 = formant path, 1 = measured
        boolean nsWasSilent = true;                                  // seed the level match on entry
        final double nsCoef = 1.0 - Math.exp(-1.0 / (0.030 * fs));   // 30 ms
        final double nsXCoef = 1.0 - Math.exp(-1.0 / (0.005 * fs));  // 5 ms path switch
        if (!webSynth && vm.harmonicFreqs != null && vm.harmonicFreqs.length > 4
                && (vm.harmonics.size() > 0 || (vm.neural != null && vm.neuralEnabled))) {
            hv = new HarmonicVoice();
            ns = new NoiseShape();
            fv = (frameSequence && !stick) ? new FrameVoice() : null;
            if (fv != null) fv.setSampleRate(fs);
            ns.setSampleRate(fs);
            hv.setSampleRate(fs);
            hv.reset();
        }
        final NeuralBandScratch neuralScratch = (hv != null && vm.neural != null && vm.neuralEnabled)
                ? NEURAL_BANDS.get() : null;
        if (neuralScratch != null) {
            neuralScratch.ensure(vm.harmonicFreqs.length);
            neuralScratch.reset();
        }
        // A nasal coda lives only in the measured band: Mandarin writes the rime as one phoneme
        // (a_n), so if the bank trained that rime from the plain vowel there is no coda left and
        // "shan" is sung as "sha". This pack measured exactly that (a_n identical to a, 0.0 dB), so
        // the anti-resonance goes back on the SIGNAL. It has to be the signal, not the envelope grid:
        // HarmonicVoice normalises every table to a fixed RMS, which undid most of an envelope notch
        // and pushed the peak from 0.136 to 0.478 (a much louder, peaky vowel).
        NasalNotch nasalEq = null;
        double nasalMix = 0.0, nasalTarget = 0.0;
        final double nasalCoef = 1.0 - Math.exp(-1.0 / (0.012 * fs));
        String nasalSym = "";
        if (hv != null) {
            nasalEq = new NasalNotch(fs);
            nasalEq.set(1100.0, 1.0, -18.0);
        }
        double hw = 0;                                  // 0 = formant path, 1 = harmonic path
        long hwHi = 0;
        double[] envMix = (hv != null) ? new double[vm.harmonicFreqs.length] : null;
        double[] curveA = (hv != null) ? new double[vm.harmonicFreqs.length] : null;
        double[] curveB = (hv != null) ? new double[vm.harmonicFreqs.length] : null;
        double[] curveC = (hv != null) ? new double[vm.harmonicFreqs.length] : null;
        double[] curveD = (hv != null) ? new double[vm.harmonicFreqs.length] : null;
        double[] curveE = (hv != null) ? new double[vm.harmonicFreqs.length] : null;
        double seqGain = 1.0;      // measured intra-note level swell of the stored frame sequence
        double prevF0 = 0.0;       // previous frame pitch, the sampled model needs it as context
        // octaves above 1 kHz for every grid point, so BRI can tilt the measured spectrum
        double[] octAbove1k = null;
        if (hv != null) {
            octAbove1k = new double[vm.harmonicFreqs.length];
            for (int k = 0; k < octAbove1k.length; k++) {
                double f = vm.harmonicFreqs[k];
                octAbove1k[k] = f > 1000.0 ? Math.log(f / 1000.0) / Math.log(2.0) : 0.0;
            }
        }

        // Scratch grid for the vocal-tract-length warp. A measured envelope carries the formants of
        // whoever was recorded; formantScale is a singer trait, so the ENVELOPE has to move too —
        // the harmonic path never runs through the formant filter at all.
        double[] envWarp = (hv != null) ? new double[vm.harmonicFreqs.length] : null;

        // The pack shelf is the average spectral envelope measured from the user's own voicebank.
        // Applied raw it also changes the overall level and over-dips the presence band, so the
        // curve is centred on 0 dB (level preserved) and damped to 60% before it is used as colour.
        EqFilter eq = null;
        if (webSynth) eq = bankColourEq(vm, fs);
        if (eq == null && hv == null && vm.shelfFreqs != null && vm.shelfGains != null && vm.shelfFreqs.length > 0) {
            int sn = Math.min(vm.shelfFreqs.length, vm.shelfGains.length);
            double[] g = new double[sn];
            double mean = 0;
            for (int i = 0; i < sn; i++) mean += vm.shelfGains[i];
            mean /= Math.max(1, sn);
            for (int i = 0; i < sn; i++) g[i] = (vm.shelfGains[i] - mean) * 0.6;
            eq = new EqFilter();
            eq.setSampleRate(fs);
            eq.setCurve(vm.shelfFreqs, g);
            if (eq.isBypassed()) eq = null;
        }

        double[] fm = new double[5], bw = new double[5], fmT = new double[5], bwT = new double[5];
        int segIdx = 0;
        PhonemeDef cur = segs.get(0).ph;
        for (int k = 0; k < 5; k++) { fm[k] = formantOf(cur, k, vm); bw[k] = bwOf(cur, k); fmT[k] = fm[k]; bwT[k] = bw[k]; }

        double[] pv = new double[9];     // 8 VOCALOID controls + normalized DYN
        final boolean neuralBank = vm.neuralBank;
        final VoiceModel.NeuralParams np = vm.neuralParams;
        final double npBreath = neuralBank ? (np.breath - 0.5) * 0.35 : 0.0;
        final double npBright = neuralBank ? (0.5 - np.brightness) * 0.35 : 0.0;
        final double npTension = neuralBank ? (np.tension - 0.5) * 0.18 : 0.0;
        final double npClarity = neuralBank ? (0.72 + 0.56 * np.clarity) : 1.0;
        double f0 = 220;
        int lastCtl = -ctlStep;
        double smoothCtl = 1.0 - Math.exp(-(double) ctlStep / (0.005 * fs));
        double bwScale = 1.0;
        double genMul = 1.0;
        double hTarget = 0.0;
        // WORLDLINE-R style continuous rendering: the native engines already interpolate pitch and
        // formants, but the summed output gain was applied straight at control rate. A short
        // one-pole continuity filter keeps phoneme/expression gain changes click-free for all
        // engines without touching the source, the formant state or the consonant balance.
        double gainSm = 0.0;
        double gainCoef = 1.0 - Math.exp(-1.0 / (0.0005 * fs));

        for (int i = 0; i < n; i++) {
            while (segIdx < segs.size() - 1 && i >= segs.get(segIdx).s1) segIdx++;
            Seg sg = segs.get(segIdx);
            cur = sg.ph;

            if (i - lastCtl >= ctlStep) {
                lastCtl = i;
                double sec = i / (double) fs;
                long absTick = TimeUtil.secToTick(song, sec);
                sampleParams(part, absTick, pv, vm);
                PhonemeDef next = segIdx + 1 < segs.size() ? segs.get(segIdx + 1).ph : null;
                int trans = (int) (0.035 * fs);
                int remain = sg.s1 - i;
                if (next != null && remain < trans) {
                    double w = 1.0 - remain / (double) trans;
                    blend(cur, next, w, vm, fmT, bwT);
                } else {
                    blend(cur, null, 0, vm, fmT, bwT);
                }
                // A diphthong must move: its stored formants are only the centroid of
                // the rime, so without this the cascade sits still and "ai" is sung as
                // one long "a". Same windows as the measured path below.
                if (cur.glideTo != null && !cfg.sampleFaithful) {
                    glideHits++;
                    lastGlideSym = cur.sym;
                    double gp = curvePos(sg, i, fs);
                    double gwF = glideFromW(gp), gwT = glideToW(gp);
                    PhonemeDef df = (cur.glideFrom != null) ? PhonemeTable.getOrDefault(cur.glideFrom) : null;
                    PhonemeDef dt = PhonemeTable.getOrDefault(cur.glideTo);
                    for (int k = 0; k < 5; k++) {
                        double base = fmT[k];
                        fmT[k] = base * (1 - gwF - gwT)
                                + ((df != null) ? formantOf(df, k, vm) * gwF : 0)
                                + formantOf(dt, k, vm) * gwT;
                    }
                }
                for (int k = 0; k < 5; k++) {
                    fm[k] += (fmT[k] - fm[k]) * smoothCtl;
                    bw[k] += (bwT[k] - bw[k]) * smoothCtl;
                }
                double clearAmt = neuralBank ? 0.30 * np.clarity : 0.0;
                bwScale = clamp(1.0 - pv[3] * (0.35 + clearAmt), 0.45, 1.8);
                double genResp = neuralBank ? (0.5 + 0.5 * np.tension) : 0.5;
                genMul = Math.pow(2.0, (pv[5] - 0.5) * (0.5 * (genResp / 0.5)));  // GEN: vocal tract length
                for (int k = 0; k < 5; k++) ff.setFormant(k, fm[k] * genMul, bw[k] * bwScale);
                // A stop's release is mostly noise through the place band. It used to run through the
                // formant cascade alone, whose F1 sits at 250 Hz for every place, so p/t/k all came
                // out with the same low-frequency blip. Driving the parallel band hard makes the
                // burst's spectrum follow noiseFc/noiseBw, which is what carries the place cue.
                // The stop burst has to be dominated by the place band, not by the formant cascade:
                // the cascade's second resonance sits near 1.5 kHz for p, t and k alike, which is why
                // the three releases still measured the same after the bands were narrowed. The
                // parallel band (noiseFc/noiseBw) is what carries the place, so it is driven well
                // above unity for a stop.
                // setFricGain clamps at 1.0, so the place band is lifted with its OWN peak gain
                // instead: at gain 1.0 the cascade still dominated and p/t/k kept measuring the same.
                ff.setFricGain(clamp(cur.type == PhonemeDef.T_STOP ? 1.0 : cur.noise, 0, 1));
                ff.setFricBand(0, Math.max(150, cur.noiseFc), Math.max(100, cur.noiseBw),
                        cur.type == PhonemeDef.T_STOP ? 6.0 : 1.0);
                ff.setTilt(clamp((0.5 - pv[2] + vm.tiltBias + npBright) * 0.6, -1, 1));
                // the formant fallback needs the nasal zero too: without it a coda that the bank did
                // not measure is sung as a plain oral vowel on the generic path as well
                ff.setZero(0, 0, 0);

                if (hv != null) {
                    // pick the measured band closest to the note's f0 for this phoneme (and the next one
                    // while we are inside the transition window), then blend the two spectra
                    // position inside this phoneme segment, used both by the measured frame
                    // sequence and by the experimental neural envelope. Transient-preserving: the
                    // onset and the release keep an absolute duration, only the steady part takes
                    // the note length (see curvePos).
                    double segPos = curvePos(sg, i, fs);
                    if (cur.nasalZero > 0.01) {
                        if (!cur.sym.equals(nasalSym)) {
                            nasalSym = cur.sym;
                            nasalEq.set(nasalZeroHz(cur.sym), 1.0, -18.0);
                        }
                        // the vowel is mildly nasalised, the coda is fully nasal. nasalZero alone
                        // halves the effect (a_n is 0.5), and at half mix the notch measured only
                        // 2 dB, so the amount is normalised to 1 for any measured nasal rime.
                        double amt = clamp(cur.nasalZero * 2.0, 0, 1);
                        nasalTarget = amt * (0.35 + 0.65 * segPos * segPos);
                    } else {
                        nasalTarget = 0.0;
                    }
                    int neuralTick = i / ctlStep;
                    VoiceModel.HarmonicBand b1 = (neuralScratch != null)
                            ? neuralBand(vm, cur.sym, f0, pv[8], segPos,
                                    neuralScratch.current, neuralScratch.currentMeasured,
                                    neuralScratch.currentCache, neuralTick)
                            : null;
                    if (b1 == null) b1 = vm.bandFor(cur.sym, f0, pv[8]);
                    VoiceModel.HarmonicBand b2 = null;
                    if (next != null && remain < trans && neuralScratch != null) {
                        b2 = neuralBand(vm, next.sym, f0, pv[8], segPos,
                                neuralScratch.next, neuralScratch.nextMeasured,
                                neuralScratch.nextCache, neuralTick);
                        if (b2 == null) b2 = vm.bandFor(next.sym, f0, pv[8]);
                    } else if (next != null) {
                        b2 = vm.bandFor(next.sym, f0, pv[8]);
                    }
                    boolean voicedCur = isVoiced(cur);
                    double w2 = 0;
                    if (b2 != null && next != null && remain < trans) w2 = 1.0 - remain / (double) trans;
                    boolean sampled = voicedCur && vm.sampleNet != null && vm.sampleNet.indexOf(cur.sym) >= 0;
                    if (sampled) {
                        if (!SAMPLED_LOGGED) {
                            SAMPLED_LOGGED = true;
                            android.util.Log.i("V4Tune", "sampled voice active: " + vm.id + " sym=" + cur.sym);
                        }
                        // v11.1: the sampled acoustic model predicts this frame's harmonic envelope
                        // straight from the user's own takes instead of the measured band table
                        int slen = vm.harmonicFreqs.length;
                        SampleNet.fillGrid(vm.sampleNet, cur.sym, f0, segPos, 0.8, prevF0,
                                vm.harmonicFreqs, envMix);
                        // the sampled model predicts shape only: match the measured band's level so
                        // the sampled voice sits at the same loudness as the rest of the bank
                        double[] ref = (b1 != null) ? b1.curveAt(segPos, curveA) : null;
                        if (ref != null) {
                            double mRef = 0, mPred = 0;
                            for (int k = 0; k < slen; k++) { mRef += ref[k]; mPred += envMix[k]; }
                            double shift = (mRef - mPred) / slen;
                            for (int k = 0; k < slen; k++) envMix[k] += shift;
                        }
                        hTarget = 1.0;
                        double stilt = (pv[2] - 0.5) * 12.0 + vm.tiltBias * 6.0 + npBright * 18.0;
                        if (stilt != 0.0 && octAbove1k != null) {
                            for (int k = 0; k < slen; k++) envMix[k] += stilt * octAbove1k[k];
                        }
                        seqGain = 1.0;
                        if (fv != null) fv.setFrame(f0, vm.harmonicFreqs,
                                warpEnvelope(vm.harmonicFreqs, envMix, vm.formantScale, envWarp), true, FRAME_GAIN);
                        if (ns != null) ns.reset();
                    } else if (b1 != null || b2 != null) {
                        int len = vm.harmonicFreqs.length;
                        // BRI 0..1 (0.5 neutral) tilts the measured spectrum up to +-6 dB/oct above 1 kHz
                        double tiltDb = (pv[2] - 0.5) * 12.0 + vm.tiltBias * 6.0 + npBright * 18.0;
                        // v8: the take's own drift is damped (see steadyCurve); the old call
                        // replayed one recording's wander across the whole note.
                        double[] c1 = (b1 != null) ? steadyCurve(b1, segPos, curveA) : null;
                        double[] c2 = (b2 != null) ? steadyCurve(b2, segPos, curveB) : null;
                        boolean gliding = cur.glideTo != null && c1 != null;
                        if (gliding) {
                            glideHits++;
                            lastGlideSym = cur.sym;
                        }
                        for (int k = 0; k < len; k++) {
                            double d1 = (c1 != null) ? c1[k] : ((c2 != null) ? c2[k] : -90.0);
                            double d2 = (c2 != null) ? c2[k] : d1;
                            envMix[k] = d1 + (d2 - d1) * w2;
                            if (tiltDb != 0.0 && octAbove1k != null) envMix[k] += tiltDb * octAbove1k[k];

                        }
                        // The bank stores one static centroid per diphthong rime, and the
                        // measured curves of these rimes measured within 4 dB of their first
                        // vowel (ai vs a), so the stored band cannot carry the movement at all.
                        // The rime's formant trajectory does: F1/F2 walk from the onset vowel
                        // to the off-glide vowel and the envelope follows them.
                        if (gliding && cfg.sampleFaithful) gliding = false;
                        if (gliding) {
                            if (!GLIDE_LOGGED) {
                                GLIDE_LOGGED = true;
                                android.util.Log.i("V4Tune", "diphthong glide active: sym=" + cur.sym
                                        + " from=" + cur.glideFrom + " to=" + cur.glideTo);
                            }
                            // only the off-glide half is rebuilt: the onset keeps the bank's own
                            // measured colour (rebuilding it too made "ai" start further from "a")
                            double g = 0.85 * smooth01((segPos - 0.15) / 0.75);
                            if (g > 0.001) {
                                diphthongEnvelope(cur, segPos, vm.harmonicFreqs, curveE, vm);
                                for (int k = 0; k < len; k++) envMix[k] = envMix[k] * (1.0 - g) + curveE[k] * g;
                            }
                        }
                        double lvlDb = (b1 != null) ? b1.levelAt(segPos) : 0.0;
                        if (lvlDb > 6.0) lvlDb = 6.0; else if (lvlDb < -6.0) lvlDb = -6.0;
                        seqGain = Math.pow(10.0, lvlDb / 20.0);
                        if (fv != null) {
                            if (b1 != null) {
                                fv.setFrame(f0, vm.harmonicFreqs,
                                        warpEnvelope(vm.harmonicFreqs, envMix, vm.formantScale, envWarp),
                                        voicedCur, seqGain * FRAME_GAIN);
                            } else {
                                // this phoneme was never measured: sing it with the formant path.
                                // V4 treats the same situation as an event worth reporting ("General
                                // VQM configuration will be used for this singer"): a voicebank that
                                // silently sings half its syllables with the generic model is
                                // indistinguishable from one that measured everything, so the
                                // fallback leaves a trace that the wizard and the logs can show.
                                fv.clear();
                                noteFallback(cur.sym);
                            }
                        }
                        // an unvoiced consonant the bank measured: shape the noise with that spectrum
                        if (ns != null) {
                            // A fricative the bank's own SND records measured beats the generic shape:
                            // the converter names a class only when its spectrum really matches the
                            // CHN signature, so this is the bank's own noise.
                            double[] measured = voicedCur ? null : vm.noiseDb.get(cur.sym);
                            if (measured != null) {
                                double[] f = vm.noiseFreqs.length > 1 ? vm.noiseFreqs : vm.harmonicFreqs;
                                if (measured.length == f.length) ns.set(f, measured, 30.0);
                                else ns.reset();
                            } else if (!voicedCur && b1 != null) {
                                ns.set(vm.harmonicFreqs, envMix, 30.0);
                            } else {
                                ns.reset();
                            }
                        }
                        // A measured band only contains harmonics that its own frames had: below the
                        // band's f0 there is no data, and a low note would lose its fundamental.
                        // Extend the curve downwards from the band's f0 with a gentle source roll-off.
                        double anchorF = (b1 != null) ? b1.f0 : b2.f0;
                        if (anchorF > vm.harmonicFreqs[0]) {
                            double anchorDb = gridInterp(vm.harmonicFreqs, envMix, anchorF);
                            for (int k = 0; k < len; k++) {
                                double f = vm.harmonicFreqs[k];
                                if (f < anchorF) {
                                    double oct = Math.log(anchorF / f) / Math.log(2.0);
                                    envMix[k] = anchorDb - 6.0 * oct;
                                }
                            }
                        }
                        hv.setShape(vm.harmonicFreqs,
                                warpEnvelope(vm.harmonicFreqs, envMix, vm.formantScale, envWarp), f0);
                        hTarget = (b1 != null && voicedCur) ? 1.0 : ((b2 != null && w2 > 0.2) ? 1.0 : 0.0);
                    } else {
                        hTarget = 0.0;
                    }
                    hv.setBreath(clamp(pv[1] + vm.breathBias * 0.35 + npBreath, 0, 1) * 0.5);
                // A voicebank that was measured from recordings keeps a little aspiration under the
                // harmonics: a pure harmonic stack has no aperiodic energy, which is heard as the
                // dry "digital" tone. The amount follows the bank's own breath character so a bright
                // bank does not turn breathy.
                // a slow flutter (0.7 Hz, +-35 %) on the aspiration amount: a frozen noise bed is as
                // much of a tell as a frozen spectrum - a real voice's breathiness breathes.
                double flutter = 1.0 + 0.35 * Math.sin(2 * Math.PI * 0.7 * (i / (double) fs));
                hv.setAiry(clamp((0.18 + vm.breathBias * 0.55 + npBreath * 0.6) * flutter, 0.0, 0.45));
                }
                hw += (hTarget - hw) * smoothCtl;
                if (hw < 0.001) hw = 0; else if (hw > 0.999) hw = 1;
            }

            // pitch (interpolated between control points)
            int ci = Math.min(i / ctlStep, ctlN - 1);
            int ci2 = Math.min(ci + 1, ctlN - 1);
            double frac = (i - ci * ctlStep) / (double) ctlStep;
            f0 = f0c[ci] + (f0c[ci2] - f0c[ci]) * clamp(frac, 0, 1);
            if (Double.isNaN(f0) || f0 < 20) f0 = 20;
            prevF0 = f0;

            double dyn = pv[0], bre = pv[1], ope = pv[4], gwl = pv[7];
            // OPE 127 (default) is neutral; smaller = more pressed/closed glottis
            double oq = clamp(0.55 + (ope - 1.0) * 0.25 + vm.oqBias - npTension, 0.25, 0.95);
            double tilt = clamp(0.5 - pv[2] + vm.tiltBias + npBright, 0.0, 1.0);
            double breath = clamp(bre + vm.breathBias * 0.35 + npBreath, 0, 1);
            // web-style colour presets: bright cuts the tilt and tightens the glottis a little,
            // soft/whisper trade brightness for aspiration
            if (voiceColor == 1) {
                tilt = clamp(tilt - 0.16, 0.0, 1.0);
                oq = clamp(oq - 0.03, 0.25, 0.95);
            } else if (voiceColor == 2) {
                tilt = clamp(tilt + 0.16, 0.0, 1.0);
                breath = clamp(breath + 0.10, 0, 1);
            } else if (voiceColor == 3) {
                tilt = clamp(tilt + 0.30, 0.0, 1.0);
                breath = clamp(breath + 0.26, 0, 1);
                oq = clamp(oq + 0.06, 0.25, 0.95);
            }

            float exc;
            if (stickSrc != null) {
                // the fold model's own mechanics replace the pulse table: pressure/tension come
                // from the trained parameters, the note's pitch is the only per-sample input
                exc = stickSrc.sample(f0);
            } else {
                exc = src.sample(f0, oq, tilt, breath * 0.35);
            }
            // voicing is a property of the phoneme, not a constant: the glottal pulse used to run at
            // full level for every segment, so a voiceless stop or fricative was sung *with* voicing
            // and its place cue was buried under a voiced blip (p/t/k measured 0.5 dB apart).
            exc *= (float) clamp(cur.voiced, 0, 1);
            // A stop's release is a burst of broadband noise through the place band, not the
            // breath-dependent hiss the other phonemes use: noiseOnly(breath*0.5+0.05) left the
            // parallel band at a fraction of the cascade, which is why p/t/k all began with the
            // cascade's 1.5 kHz smudge and measured under 1 dB apart.
            float noise = src.noiseOnly(cur.type == PhonemeDef.T_STOP ? 0.85 : breath * 0.5 + 0.05);
            if (gwl > 0.02) {
                exc *= (float) (1.0 - gwl * 0.25 * (0.5 + 0.5 * Math.sin(2 * Math.PI * 24.0 * i / fs)));
            }

            // Entering or leaving the measured-noise path must not step: the first version switched
            // instantly and both the jump and the filter-state reset were heard as a buzz.
            double nsTarget = (measuredNoise && ns != null && ns.isActive()) ? 1.0 : 0.0;
            nsMix += (nsTarget - nsMix) * nsXCoef;
            if (nsMix < 1e-4) nsMix = 0.0; else if (nsMix > 0.9999) nsMix = 1.0;
            if (nsTarget == 0.0 && nsMix == 0.0) nsWasSilent = true;

            float y;
            if (stick) {
                // Fold-model first, with a small measured singer-spectrum reference. This keeps
                // the physical source dominant while correcting the spectral identity that the
                // phone-side physical tract alone cannot fit to a particular recording.
                // Respect the same harmonic-path weight that gates the conventional branch.
                // During a stop release hw is already near 1 (the next vowel's harmonic table is
                // taking over); passing the full fricative burst into the fold path produced the
                // 0.68-peak t_h/t explosions in the built-in demo. Fade the fricative noise with
                // (1-hw), and weight the measured reference by hw so an unvoiced consonant does
                // not carry a frozen vowel table.
                float fold = ff.filter(exc, noise * (float) (1.0 - hw));
                if (hv != null && hw > 0.0001 && hv.isActive()) {
                    float measured = hv.sample() * (float) HARMONIC_GAIN;
                    double refWeight = STICK_REFERENCE_MIX * hw;
                    y = (float) (fold * (1.0 - refWeight) + measured * refWeight);
                } else {
                    y = fold;
                    if (hv != null) hv.sample();
                }
            } else if (frameSequence && fv != null && fv.isActive()) {
                // one real measured frame per hop, concatenated by overlap-add
                y = fv.sample();
                if (hv != null) hv.sample();   // keep the phase running for the fallback path
            } else if (nsMix > 0.0) {
                // Measured fricative spectrum. The level follows the formant path it replaces:
                // the measured curve is normalised to its own peak, and using it directly made
                // every fricative equally loud (s, x, f, z`, ts` all at -4.2 dB), which threw away
                // a real cue and was heard as a loss of clarity.
                float ref = ff.filter(exc, noise);
                float shaped = ns.process(src.noiseOnly(0.55f)) * NS_GAIN * noiseGain;
                if (nsWasSilent) {
                    // Seed the level comparison on the first sample of the path. Starting from zero
                    // made the ratio hit its ceiling for a few milliseconds: a burst of loud noise at
                    // the front of every fricative, heard as an electric crackle.
                    nsRmsRef = ref * ref;
                    nsRmsNew = shaped * shaped;
                    nsWasSilent = false;
                }
                nsRmsRef += (ref * ref - nsRmsRef) * nsCoef;
                nsRmsNew += (shaped * shaped - nsRmsNew) * nsCoef;
                double match = Math.sqrt(Math.max(1e-9, nsRmsRef) / Math.max(1e-9, nsRmsNew));
                // The floor matters: the path it replaces runs through the formant filter and is much
                // quieter, so the match has to be allowed to attenuate a lot. Clamping it at 0.3 left
                // the fricative several times too loud - a blast of noise in front of the note.
                match = clamp(match, 0.02, 3.0);
                // crossfade against the formant path instead of replacing it outright
                y = (float) ((shaped * match) * nsMix + ref * (1.0 - nsMix));
                if (hv != null) hv.sample();
            } else if (hv != null && hw > 0) {
                float yf = ff.filter(exc, noise);
                float yh = hv.sample();
                // the measured table is normalised to its own fixed RMS; match the formant path so
                // switching between a built-in and an imported singer does not jump in loudness
                y = (float) (yh * HARMONIC_GAIN * hw + yf * (1.0 - hw));
            } else {
                y = ff.filter(exc, noise);
                if (hv != null) hv.sample();   // keep the phase running so the fade-in is seamless
            }
            if (eq != null) y = eq.filter(y);
            nasalMix += (nasalTarget - nasalMix) * nasalCoef;
            if (nasalEq != null) {
                float yn = nasalEq.process(y);
                if (nasalMix > 1e-4) y = (float) (y * (1.0 - nasalMix) + yn * nasalMix);
            }
            double env = envelope(sg, i, fs);
            double g = env * dyn * cur.gain * vm.gain;
            if (hv != null) g *= (1.0 - hw) + hw * seqGain;   // measured swell only while the real frames drive it
            // Consonant balance. Measured before this fix, every noise-type consonant sat AT or ABOVE
            // the vowel (s: +4.8 dB, peak 0.38) which is heard as a "burst" in front of each syllable.
            // In real singing the consonant sits well below the vowel, so scale by manner:
            //   fricatives / affricates  ~ -7 dB,  nasals / liquids / glides ~ -4 dB,  stops ~ -10 dB
            // Voiceless phonemes lost the glottal source they used to be sung with (see the
            // exc *= cur.voiced gate), which took ~9 dB off every fricative; the manner balance
            // below is re-scaled so the consonant sits at the same place under the vowel as before.
            switch (cur.type) {
                case PhonemeDef.T_FRIC:
                    // v26H1128V5: /s/ measured 5.1 dB ABOVE the vowel body (sa), /c/ 3.4 dB - an
                    // "unexpected burst" in front of every sibilant syllable. A sung sibilant sits
                    // under the vowel, so the fricative share is cut; the affricate below keeps its
                    // own value because zha/cha measured -5.0/-2.9 dB and do not need it.
                    g *= 1.2 * vm.consonantGain;
                    break;
                case PhonemeDef.T_AFFRIC:
                    g *= 1.9 * vm.consonantGain;
                    break;
                case PhonemeDef.T_ASPIR:
                    g *= 1.5 * vm.consonantGain;
                    break;
                case PhonemeDef.T_NASAL:
                case PhonemeDef.T_LIQUID:
                case PhonemeDef.T_GLIDE:
                    g *= 0.75 * vm.consonantGain;    // nasals/liquids/glides stay audible
                    break;
                case PhonemeDef.T_STOP:
                    g *= 0.90;
                    break;
                default:
                    break;
            }
            if (neuralBank) {
                // articulation is the point of a neural voicebank: consonants get closer to the
                // vowel instead of being buried, which is what makes the words read as clearer.
                switch (cur.type) {
                    case PhonemeDef.T_FRIC:
                    case PhonemeDef.T_AFFRIC:
                    case PhonemeDef.T_ASPIR:
                    case PhonemeDef.T_NASAL:
                    case PhonemeDef.T_LIQUID:
                    case PhonemeDef.T_GLIDE:
                        g *= npClarity;
                        break;
                    default:
                        break;
                }
            }
            if (hw > 0.5) hwHi++;
            gainSm += (g - gainSm) * gainCoef;
            out[i] = (float) (y * gainSm);
        }
        lastHarmonicFraction = n > 0 ? hwHi / (double) n : 0.0;

        if (cfg.breathSounds && vm.breathSoundAmount > 0.01) addBreathSounds(out, segs, fs, vm);

        for (int i = 0; i < n; i++) {
            double v = out[i] * cfg.masterGain;
            out[i] = (float) (Math.tanh(v * 1.1) * 0.95);
        }
        if (stick) {
            float pk = 0f;
            for (int i = 0; i < n; i++) { float m = Math.abs(out[i]); if (m > pk) pk = m; }
            lastStickPeak = pk; // diagnostic only: preserve true source loudness for fair A/B fitting
        }
        return out;
    }

    /** pre-normalisation peak of the last BriStick pass, for the audition log */
    public static float lastStickPeak = 0f;

    // ------------------------------------------------------------- segmenting

    static ArrayList<Seg> buildSegments(Song song, Part part, List<Note> notes, VoiceModel vm,
                                        int fs) {
        ArrayList<Seg> segs = new ArrayList<Seg>();
        for (int i = 0; i < notes.size(); i++) {
            Note nt = notes.get(i);
            double sA = TimeUtil.tickToSec(song, nt.pos);
            double sB = TimeUtil.tickToSec(song, nt.pos + nt.dur);
            int i0 = (int) Math.round(sA * fs);
            int i1 = (int) Math.round(sB * fs);
            if (i1 <= i0 + 4) continue;
            if (!segs.isEmpty()) {
                int prev = segs.get(segs.size() - 1).s1;
                if (prev > i0) i0 = prev;
                if (i1 <= i0 + 4) continue;
            }
            buildNoteSegments(segs, nt, vm, i0, i1, fs);
        }
        return segs;
    }

    static void buildNoteSegments(List<Seg> segs, Note nt, VoiceModel vm, int i0, int i1, int fs) {
        List<String> syms = resolvePhonemes(nt, vm);
        if (syms.isEmpty()) syms.add("a");
        ArrayList<PhonemeDef> defs = new ArrayList<PhonemeDef>();
        for (String s : syms) defs.add(PhonemeTable.getOrDefault(s));
        if (defs.isEmpty()) return;

        int total = i1 - i0;
        int lead = 0, firstVowel = 0;
        boolean sawVowel = false;
        for (int i = 0; i < defs.size(); i++) {
            PhonemeDef d = defs.get(i);
            if (d.type == PhonemeDef.T_VOWEL) { firstVowel = i; sawVowel = true; break; }
            lead += (int) (d.durDef * fs);
            firstVowel = i + 1;
        }
        if (!sawVowel) firstVowel = defs.size();
        // The vowel is what makes a syllable recognisable. Lead consonant and coda used to be
        // budgeted separately (45% + 25%), which on a 100 ms note left a 30 ms vowel - fast
        // passages turned to mush. They now share one budget and the vowel keeps the rest.
        boolean tight = total < 0.25 * fs;                       // fast notes
        int vowelFloor = (int) (total * (tight ? 0.60 : 0.55));
        int budget = Math.max(0, total - vowelFloor);            // what consonants may use together
        int maxLead = Math.min((int) (total * 0.45), budget);
        if (lead > maxLead) lead = maxLead;

        boolean hasCoda = false;
        int coda = 0;
        if (defs.size() > 1 && firstVowel < defs.size()) {
            PhonemeDef last = defs.get(defs.size() - 1);
            if (last.type == PhonemeDef.T_NASAL || last.type == PhonemeDef.T_LIQUID) {
                hasCoda = true;
                coda = Math.min((int) (last.durDef * fs),
                        Math.min((int) (total * 0.25), Math.max(0, budget - lead)));
            }
        }
        // VOCALOID sings the leading consonant BEFORE the note start ("borrowing" the time), so the
        // vowel lands on the beat. Without this the vowel arrives a consonant too late and fast
        // passages sound behind the grid.
        // a note that follows the previous one immediately is sung legato: the envelope must
        // not dip at the join (that dip is what made phrases sound chopped)
        int prevSegEnd = segs.isEmpty() ? -1 : segs.get(segs.size() - 1).s1;
        boolean legato = prevSegEnd >= 0 && i0 >= prevSegEnd && (i0 - prevSegEnd) <= (int) (0.035 * fs);
        if (legato) segs.get(segs.size() - 1).legatoOut = true;
        int leadStart = i0;
        if (lead > 0 && firstVowel > 0) {
            int prevEnd = 0;
            if (!segs.isEmpty()) prevEnd = segs.get(segs.size() - 1).s1;
            // The consonant is sung before the beat so the vowel lands on it, but 90 ms of that read
            // as a puff of air in front of every syllable. 55 ms still places the vowel on the
            // beat without turning the onset into a separate sound.
            int head = Math.min((int) (fs * 0.055), lead);
            leadStart = Math.max(prevEnd, i0 - head);
        }
        int bodyStart = leadStart + lead;      // the vowel starts here (== i0 unless it had to be squeezed)
        int bodyEnd = i1 - (hasCoda ? coda : 0);
        if (bodyEnd <= bodyStart) bodyEnd = Math.min(i1, bodyStart + 1);

        int curp = leadStart;
        for (int i = 0; i < firstVowel && i < defs.size(); i++) {
            int len = (lead * (i + 1)) / Math.max(1, firstVowel) - (lead * i) / Math.max(1, firstVowel);
            Seg sg = new Seg();
            sg.s0 = curp;
            sg.s1 = Math.min(i1, curp + Math.max(1, len));
            sg.ph = defs.get(i);
            sg.vowel = false;
            sg.legatoIn = legato;
            segs.add(sg);
            curp = sg.s1;
        }
        int vEnd = hasCoda ? defs.size() - 1 : defs.size();
        int nv = Math.max(1, vEnd - firstVowel);
        for (int i = firstVowel; i < vEnd; i++) {
            int a = bodyStart + (bodyEnd - bodyStart) * (i - firstVowel) / nv;
            int b = bodyStart + (bodyEnd - bodyStart) * (i - firstVowel + 1) / nv;
            Seg sg = new Seg();
            sg.s0 = a;
            sg.s1 = Math.max(a + 1, b);
            sg.ph = defs.get(i);
            sg.vowel = true;
            sg.legatoIn = legato;
            segs.add(sg);
        }
        if (hasCoda) {
            Seg sg = new Seg();
            sg.s0 = bodyEnd;
            sg.s1 = i1;
            sg.ph = defs.get(defs.size() - 1);
            sg.vowel = false;
            segs.add(sg);
        }
        for (int i = 1; i < segs.size(); i++) {
            if (segs.get(i).s0 < segs.get(i - 1).s1) segs.get(i).s0 = segs.get(i - 1).s1;
            if (segs.get(i).s1 <= segs.get(i).s0) segs.get(i).s1 = segs.get(i).s0 + 1;
        }
    }

    public static List<String> resolvePhonemes(Note nt, VoiceModel vm) {
        ArrayList<String> out = new ArrayList<String>();
        if (nt.phoneme != null && nt.phoneme.trim().length() > 0) {
            // user typed phonemes: keep the case-sensitive VOCALOID CHN symbols (iE_r, N, Sil...)
            ArrayList<String> typed = new ArrayList<String>();
            for (String s : nt.phoneme.trim().split("[\\s,]+")) {
                if (s.length() == 0) continue;
                String n = PhonemeTable.normalize(s);
                typed.add(n.length() == 0 ? s : n);
            }
            // v11.1.1: a <p> column that holds the *lyric* instead of phonemes (kana or Hanzi -
            // older builds wrote the raw lyric there when the G2P could not convert it) used to
            // sail straight through: every unknown token resolves to the neutral "a" def, so a
            // whole Japanese or Chinese verse came out as "aaa". Only trust the column when every
            // token is a real symbol AND it can actually be sung (at least one vowel/nasal).
            if (isSingable(typed)) { out.addAll(typed); return out; }
        }
        String ly = nt.lyric == null ? "" : nt.lyric.trim();
        if (ly.length() == 0) { out.add("a"); return out; }
        List<String> r = null;
        // v11.1.1: the script decides the language, not the voicebank. A kana lyric always reads as
        // Japanese and a Hanzi lyric as Chinese; only romaji needs the bank's language to break the
        // tie. Before this, a Chinese bank reading "さくら" went through the Chinese path first, and
        // a mixed line like "君のことが好きだ" lost every kana to it.
        boolean hasKana = false, hasHanzi = false;
        for (int i = 0; i < ly.length(); i++) {
            char c = ly.charAt(i);
            if ((c >= 0x3041 && c <= 0x3096) || (c >= 0x30A1 && c <= 0x30FA)) hasKana = true;
            else if ((c >= 0x4E00 && c <= 0x9FFF) || (c >= 0x3400 && c <= 0x4DBF)) hasHanzi = true;
        }
        if (hasKana && !hasHanzi) {
            r = JapaneseG2P.lyricToPhonemes(ly);
        } else if (hasHanzi && !hasKana) {
            r = ChineseG2P.lyricToPhonemes(ly);
        } else if (vm != null && vm.lang == 0) {
            r = JapaneseG2P.lyricToPhonemes(ly);
            if (r == null || r.isEmpty()) r = ChineseG2P.lyricToPhonemes(ly);
        } else {
            r = ChineseG2P.lyricToPhonemes(ly);
            if (r == null || r.isEmpty()) r = JapaneseG2P.lyricToPhonemes(ly);
        }
        if (r == null || r.isEmpty()) {
            String nl = PhonemeTable.normalize(ly);
            r = PhonemeTable.get(nl) != null
                    ? Collections.singletonList(nl)
                    : Collections.singletonList("a");
        }
        out.addAll(r);
        return out;
    }

    /**
     * v11.1.1: can this token list actually be sung?
     *
     * <p>The check exists because an unknown symbol quietly resolves to the neutral "a" definition:
     * a &lt;p&gt; column that carries the lyric itself (kana/Hanzi written by older builds, or a
     * hand-edited project) therefore rendered as a run of "aaa" with nothing in the UI saying so.
     * A usable column needs every token to be a real phoneme AND at least one vowel-like token,
     * because a syllable without a nucleus has nothing to carry the pitch.</p>
     */
    public static boolean isSingable(List<String> syms) {
        if (syms == null || syms.isEmpty()) return false;
        boolean nucleus = false;
        boolean allSilent = true;
        for (int i = 0; i < syms.size(); i++) {
            String s = syms.get(i);
            PhonemeDef d = (s == null) ? null : PhonemeTable.get(s);
            if (d == null) return false;                    // not a symbol at all: it is text
            int t = d.type;
            if (t == PhonemeDef.T_VOWEL || t == PhonemeDef.T_NASAL || t == PhonemeDef.T_GLIDE) nucleus = true;
            if (t != PhonemeDef.T_SIL) allSilent = false;
        }
        // an explicit "Sil" column is valid: the user asked for a rest, not for a noun vowel
        return nucleus || allSilent;
    }

    // ---------------------------------------------------------------- shaping

    /**
     * Coarse bank colour for web-fast mode: the measured harmonic envelopes are averaged over the
     * whole bank and turned into a 7-point EQ. That keeps each voicebank's tilt/peaks (so different
     * banks still sound different) without running the full HarmonicVoice machinery.
     */
    private static EqFilter bankColourEq(VoiceModel vm, double sr) {
        if (vm == null || vm.harmonicFreqs == null || vm.harmonicFreqs.length < 2
                || vm.harmonics.isEmpty()) return null;
        int n = vm.harmonicFreqs.length;
        double[] avg = new double[n];
        int count = 0;
        for (VoiceModel.HarmonicBand[] bands : vm.harmonics.values()) {
            if (bands == null) continue;
            for (VoiceModel.HarmonicBand b : bands) {
                if (b == null || b.db == null) continue;
                int m = Math.min(n, b.db.length);
                for (int i = 0; i < m; i++) avg[i] += b.db[i];
                count++;
            }
        }
        if (count == 0) return null;
        for (int i = 0; i < n; i++) avg[i] /= count;
        double[] pf = {100, 250, 500, 1000, 2000, 4000, 8000};
        double[] pg = new double[pf.length];
        double mean = 0;
        for (int j = 0; j < pf.length; j++) {
            double f = pf[j];
            int idx = 0;
            while (idx < n - 2 && vm.harmonicFreqs[idx + 1] < f) idx++;
            double f0 = vm.harmonicFreqs[idx], f1 = vm.harmonicFreqs[idx + 1];
            double w = (f1 > f0) ? (f - f0) / (f1 - f0) : 0.0;
            w = Math.max(0, Math.min(1, w));
            pg[j] = avg[idx] + (avg[idx + 1] - avg[idx]) * w;
            mean += pg[j];
        }
        mean /= pf.length;
        for (int j = 0; j < pg.length; j++) pg[j] = Math.max(-10.0, Math.min(10.0, pg[j] - mean));
        EqFilter eq = new EqFilter();
        eq.setSampleRate(sr);
        eq.setCurve(pf, pg);
        return eq.isBypassed() ? null : eq;
    }

    /**
     * Moves a measured spectral envelope along the frequency axis by {@code scale}: the value that
     * sat at f now sits at f*scale, which is what a shorter vocal tract does to every formant at
     * once. Interpolation is linear over log-frequency so peaks keep their shape instead of being
     * smeared into a staircase. scale == 1 returns the input untouched (zero cost, no copy).
     */
    static double[] warpEnvelope(double[] freqs, double[] db, double scale, double[] buf) {
        if (buf == null || db == null || freqs == null || Math.abs(scale - 1.0) < 1e-6) return db;
        int n = Math.min(freqs.length, db.length);
        for (int k = 0; k < n; k++) {
            double want = freqs[k] / scale;
            if (want <= freqs[0]) { buf[k] = db[0]; continue; }
            int lo = 0, hi = n - 1;
            if (want >= freqs[hi]) { buf[k] = db[hi]; continue; }
            while (hi - lo > 1) {
                int mid = (lo + hi) >>> 1;
                if (freqs[mid] <= want) lo = mid; else hi = mid;
            }
            double f0 = freqs[lo], f1 = freqs[hi];
            double w = (f1 > f0) ? (want - f0) / (f1 - f0) : 0.0;
            w = w < 0 ? 0 : (w > 1 ? 1 : w);
            buf[k] = db[lo] + (db[hi] - db[lo]) * w;
        }
        for (int k = n; k < buf.length; k++) buf[k] = db[Math.min(k, db.length - 1)];
        return buf;
    }

    static double formantOf(PhonemeDef ph, int i, VoiceModel vm) {
        double[] ov = vm.override(ph.sym);
        double f;
        if (ov != null && i < ov.length && ov[i] > 0) {
            // measured formant of the pack: still goes through the same sex/age scaling,
            // otherwise formantScale / f*Mul would silently do nothing for packs with data.
            f = ov[i];
        } else {
            switch (i) {
                case 0: f = ph.f1; break;
                case 1: f = ph.f2; break;
                case 2: f = ph.f3; break;
                case 3: f = ph.f4; break;
                default: f = ph.f5; break;
            }
        }
        double mul;
        switch (i) {
            case 0: mul = vm.f1Mul; break;
            case 1: mul = vm.f2Mul; break;
            case 2: mul = vm.f3Mul; break;
            case 3: mul = vm.f4Mul; break;
            default: mul = vm.f5Mul; break;
        }
        if (f <= 0) f = (i == 0 ? 500 : (i == 1 ? 1500 : (i == 2 ? 2500 : (i == 3 ? 3500 : 4500))));
        if (vm.neuralBank) {
            double n = vm.neuralParams.nasality - 0.5;
            double t = vm.neuralParams.tension - 0.5;
            if (i == 0) f *= 1.0 - 0.08 * n;            // nasal murmur pulls F1 down a little
            else if (i == 1) f *= 1.0 - 0.03 * n;
            f *= 1.0 - 0.04 * t;                        // more tension = slightly shorter tract
        }
        return f * mul * vm.formantScale;
    }

    static double bwOf(PhonemeDef ph, int i) {
        double b;
        switch (i) {
            case 0: b = ph.b1; break;
            case 1: b = ph.b2; break;
            case 2: b = ph.b3; break;
            case 3: b = ph.b4; break;
            default: b = ph.b5; break;
        }
        return b <= 0 ? (i == 0 ? 60 : (i == 1 ? 90 : (i == 2 ? 120 : 150))) : b;
    }

    static void blend(PhonemeDef a, PhonemeDef b, double w, VoiceModel vm, double[] fmT, double[] bwT) {
        for (int k = 0; k < 5; k++) {
            double fa = formantOf(a, k, vm), ba = bwOf(a, k);
            if (b != null && w > 0) {
                double fb = formantOf(b, k, vm), bb = bwOf(b, k);
                fmT[k] = fa + (fb - fa) * w;
                bwT[k] = ba + (bb - ba) * w;
            } else {
                fmT[k] = fa;
                bwT[k] = ba;
            }
        }
        if (vm.neuralBank) {
            bwT[0] *= 1.0 + 0.8 * (vm.neuralParams.nasality - 0.5);
            bwT[1] *= 1.0 + 0.25 * (vm.neuralParams.nasality - 0.5);
        }
    }

    /**
     * VOCALOID4 control parameters and their documented defaults
     * (DYN=64 BRE=0 BRI=64 CLE=0 GEN=64 OPE=127 POR=64 PIT=0 PBS=2; see docs/vsqx-format-spec.md §4).
     * v = {dynGain, breath, bri, cle, ope, gen, vib, growl}
     */
    static void sampleParams(Part part, long tick, double[] v, VoiceModel vm) {
        double dynRaw = param(part, "DYN", tick, 64);
        double dynExp = 1.0;
        if (vm != null && vm.neuralBank) dynExp = 0.8 + 0.8 * vm.neuralParams.dynamics;
        v[0] = Math.pow(10, ((dynRaw - 64.0) * 0.30 * dynExp) / 20.0);
        v[8] = clamp(dynRaw / 127.0, 0, 1);
        v[1] = param(part, "BRE", tick, 0) / 127.0;
        v[2] = param(part, "BRI", tick, 64) / 127.0;
        v[3] = param(part, "CLE", tick, 0) / 127.0;
        v[4] = param(part, "OPE", tick, 127) / 127.0;
        v[5] = param(part, "GEN", tick, 64) / 127.0;
        v[6] = param(part, "VIB", tick, 64) / 64.0;
        v[7] = param(part, "GWL", tick, 0) / 127.0;
    }

    static double dbGain(double dyn) {
        return Math.pow(10, ((dyn - 64.0) * 0.30) / 20.0);
    }

    /** segments of the current render that had no measured frames (formant fallback) */
    public static volatile int fallbackSegments = 0;
    /** distinct phoneme symbols that fell back during this process, comma separated */
    public static volatile String fallbackSymbols = "";
    private static final java.util.LinkedHashSet<String> FALLBACK_SEEN = new java.util.LinkedHashSet<>();

    /** Records one phoneme that had to be sung by the generic formant model. */
    private static void noteFallback(String sym) {
        fallbackSegments++;
        if (sym == null || sym.isEmpty()) return;
        synchronized (FALLBACK_SEEN) {
            if (FALLBACK_SEEN.contains(sym) || FALLBACK_SEEN.size() >= 24) return;
            FALLBACK_SEEN.add(sym);
            StringBuilder b = new StringBuilder();
            for (String x : FALLBACK_SEEN) { if (b.length() > 0) b.append(','); b.append(x); }
            fallbackSymbols = b.toString();
            android.util.Log.w("BriVoice", "render fallback: no measured frames for " + sym
                    + " (" + FALLBACK_SEEN.size() + " symbols without data)");
        }
    }

    /** absolute length of the onset, seconds */
    private static final double CURVE_ATK_SEC = 0.024;
    /** absolute length of the release, seconds */
    private static final double CURVE_REL_SEC = 0.055;
    /** share of the measured curve that belongs to the onset */
    private static final double CURVE_ATK_FRAC = 0.22;
    /** share of the measured curve that belongs to the release */
    private static final double CURVE_REL_FRAC = 0.30;
    /**
     * How much of the recorded take's own within-note drift is kept after the onset (0 = the take
     * is replaced by its median shape, 1 = as recorded). 0.3 keeps a little life; the measured
     * drift itself reaches 25 dB inside a single note, which is a recording artefact, not the
     * phoneme - see VoiceModel.HarmonicBand.steadyShape.
     */
    static final double STEADY_KEEP = 0.30;
    /** how many envelopes went through steadyCurve this session (diagnostics only) */
    public static int STEADY_HITS = 0;

    /**
     * Where inside the phoneme's measured curve we are, in [0,1].
     *
     * <p>VOCALOID's stretch stage is a phase vocoder with KeepAttacks / KeepReleases (the DSE4
     * TimeStretchSpec* knobs), i.e. the onset and the release hold their own duration while the
     * steady part absorbs the note length. Mapping the stored curve linearly across the whole
     * segment does the opposite: a four-times-longer note also gets a four-times-slower onset,
     * which measured 10.6 ms rise at a 0.13 s note and 78.8 ms at 1.0 s, and smeared the initial
     * consonant over the whole note. Here the first CURVE_ATK_FRAC of the curve is spent in
     * CURVE_ATK_SEC and the last CURVE_REL_FRAC in CURVE_REL_SEC; the middle stretches. The
     * mapping is piecewise linear and monotone, so nothing steps at the joins.</p>
     */
    /**
     * Anti-resonance of a nasal rime, in Hz. The dental/alveolar coda (a_n, @_n, i_n ...) puts its
     * zero near 1.1 kHz; the velar one (AN, iN, @N ...) near 2.2 kHz.
     */
    static double nasalZeroHz(String sym) {
        if (sym == null) return 1100.0;
        if (sym.endsWith("N")) return 2200.0;
        return 1100.0;
    }

    /**
     * One fixed peaking notch. The depth is applied by cross-fading the wet path against the dry one,
     * so the biquad coefficients never change while it is audible (a coefficient jump on a filter
     * holding energy is itself a click, which is what the earlier EqFilter attempt produced).
     */
    static final class NasalNotch {
        private double b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0;
        private double x1, x2, y1, y2;

        private final double sr;

        NasalNotch(double fs) {
            sr = fs;
        }

        /** RBJ peaking EQ with a negative gain. */
        void set(double freq, double q, double gainDb) {
            double A = Math.pow(10.0, gainDb / 40.0);
            double w = 2 * Math.PI * Math.max(60.0, freq) / sr;
            double alpha = Math.sin(w) / (2 * Math.max(0.2, q));
            double cw = Math.cos(w);
            double a0 = 1 + alpha / A;
            b0 = (1 + alpha * A) / a0;
            b1 = (-2 * cw) / a0;
            b2 = (1 - alpha * A) / a0;
            a1 = (-2 * cw) / a0;
            a2 = (1 - alpha / A) / a0;
        }

        float process(float in) {
            double x = in;
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1; x1 = x;
            y2 = y1; y1 = y;
            return (float) y;
        }
    }

    /**
     * Builds the harmonic envelope of a diphthong from its formant trajectory.
     * The measured band of a rime is only its centroid, so it has no movement to
     * give; these formants are the ones in {@link PhonemeTable} and they are
     * walked from the onset vowel to the off-glide vowel, which is the cue that
     * separates "ai" from a long "a".
     */
    static void diphthongEnvelope(PhonemeDef cur, double p, double[] grid, double[] out, VoiceModel vm) {
        double wT = smooth01((p - 0.15) / 0.85);
        double wF = 0.60 * (1.0 - smooth01(p / 0.50));
        PhonemeDef df = (cur.glideFrom != null) ? PhonemeTable.getOrDefault(cur.glideFrom) : null;
        PhonemeDef dt = PhonemeTable.getOrDefault(cur.glideTo);
        double[] f = new double[5], bw = new double[5];
        for (int k = 0; k < 5; k++) {
            double base = formantOf(cur, k, vm);
            f[k] = base * (1 - wF - wT)
                    + ((df != null) ? formantOf(df, k, vm) * wF : 0)
                    + ((dt != null) ? formantOf(dt, k, vm) * wT : 0);
            bw[k] = bwOf(cur, k);
        }
        double[] amp = {1.0, 0.85, 0.55, 0.3, 0.18};
        double peak = -1e9;
        for (int i = 0; i < grid.length; i++) {
            double src = -12.0 * (Math.log(grid[i] / 100.0) / Math.log(2.0));
            double env = 0;
            for (int k = 0; k < 5; k++) {
                double d = (grid[i] - f[k]) / Math.max(60.0, bw[k] * 0.5);
                env += amp[k] / (1.0 + 4.0 * d * d);
            }
            double v = src + 20.0 * Math.log10(env + 1e-9);
            out[i] = v;
            if (v > peak) peak = v;
        }
        for (int i = 0; i < grid.length; i++) out[i] -= peak;
    }

    /**
     * How much of a diphthong's onset vowel is mixed in at rime position p.
     * The onset window and the off-glide window do not overlap, so a two-target
     * rime is sung onset vowel -> stored centroid -> off-glide vowel, which is
     * what makes "ai" audibly different from a long "a".
     */
    static double smooth01(double u) {
        if (u <= 0) return 0;
        if (u >= 1) return 1;
        return u * u * (3 - 2 * u);
    }

    static double glideFromW(double p) {
        double u = clamp(p / 0.50, 0, 1);
        return 0.70 * (1.0 - u * u * (3 - 2 * u));
    }

    /** How much of the off-glide vowel is mixed in at rime position p. */
    static double glideToW(double p) {
        double u = clamp((p - 0.45) / 0.55, 0, 1);
        return 0.85 * u * u * (3 - 2 * u);
    }

    static double curvePos(Seg sg, int i, int fs) {
        int len = sg.s1 - sg.s0;
        if (len <= 0) return 0.0;
        double d = len / (double) fs;
        double t = (i - sg.s0) / (double) fs;
        if (t <= 0) return 0.0;
        if (t >= d) return 1.0;
        double atk = Math.min(CURVE_ATK_SEC, d * 0.45);
        double rel = Math.min(CURVE_REL_SEC, d * 0.45);
        if (t < atk && atk > 1e-6) return CURVE_ATK_FRAC * (t / atk);
        if (t > d - rel && rel > 1e-6) {
            double u = (d - t) / rel;
            if (u > 1.0) u = 1.0;
            return 1.0 - CURVE_REL_FRAC * u;
        }
        double mid = d - atk - rel;
        if (mid <= 1e-6) {
            double u = (t - atk) / Math.max(1e-6, d - atk);
            return CURVE_ATK_FRAC + (1.0 - CURVE_ATK_FRAC - CURVE_REL_FRAC) * clamp(u, 0, 1);
        }
        double u = (t - atk) / mid;
        return CURVE_ATK_FRAC + (1.0 - CURVE_ATK_FRAC - CURVE_REL_FRAC) * clamp(u, 0, 1);
    }

    /**
     * How much of the recorded take's own within-note motion survives. The take's drift is not
     * the phoneme: it is where that one recording happened to move. Keep it where it carries real
     * information (the first 10 % holds the consonant->vowel hand-off) and damp it afterwards so a
     * held note no longer wanders 20 dB in the 500-1200 Hz region.
     */
    public static double steadyKeep(double pos) {
        if (pos <= 0.10) return 1.0;
        if (pos >= 0.30) return STEADY_KEEP;
        double u = (pos - 0.10) / 0.20;
        return 1.0 - (1.0 - STEADY_KEEP) * (u * u * (3 - 2 * u));
    }

    /** measured envelope at {@code pos}, with the take's own drift damped (see steadyKeep) */
    static double[] steadyCurve(VoiceModel.HarmonicBand b, double pos, double[] out) {
        b.curveAt(pos, out);
        if (out.length == 0) return out;
        double[] st = b.steadyShape();
        if (st == null || st.length == 0) return out;
        double w = steadyKeep(pos);
        if (w >= 0.999) return out;
        for (int k = 0; k < out.length; k++) {
            double s = (k < st.length) ? st[k] : out[k];
            out[k] = s + (out[k] - s) * w;
        }
        STEADY_HITS++;
        return out;
    }

    static double envelope(Seg sg, int i, int fs) {
        // outside the segment there is no sound at all: before the fix, i < s0 produced a large
        // NEGATIVE gain (-|a|/atk) which leaked a loud decaying tone into every gap and before the
        // first note - heard as a "piano" note at the start of playback.
        if (i < sg.s0 || i >= sg.s1) return 0.0;
        double a = (i - sg.s0) / (double) fs;
        double d = (sg.s1 - sg.s0) / (double) fs;
        int t = sg.ph.type;
        if (t == PhonemeDef.T_SIL) return 0.0;
        if (t == PhonemeDef.T_STOP) {
            // Closure then release burst. The burst used to run at full phoneme gain, which made
            // every plosive syllable start with an audible "pop"; a real stop release sits far
            // below the vowel (aspirated ones louder than unaspirated) and is only a few ms long.
            // v26H1127V3: the burst was 35 dB under the vowel, so p/t/k all started with the same
            // inaudible blip and "清晰" was impossible. A real release sits ~12-18 dB below the
            // vowel and carries the place of articulation; the parallel fricative branch is driven
            // with the stop's own noiseFc/noiseBw (see the setFricBand call), which is what makes
            // labial / alveolar / velar bursts different instead of three copies of one click.
            double burst = Math.min(sg.ph.aspirated ? 0.014 : 0.009, d * 0.35);
            if (a < d - burst) return 0.008;                        // closure: nearly silent
            double u = (a - (d - burst)) / burst;
            // the burst is now driven by the noise branch (the glottal source is off for a
            // voiceless stop), so its level is set here rather than by the resonance cascade
            double amp = sg.ph.gain * (sg.ph.aspirated ? 0.42 : 0.26);
            double atk = Math.min(0.0015, burst * 0.4);              // 1.5 ms rise, no click
            if (u * burst < atk) return amp * (u * burst / atk);
            return amp * Math.max(0.0, 1.0 - (u * burst - atk) / Math.max(1e-6, burst - atk));
        }
        if (t == PhonemeDef.T_FRIC || t == PhonemeDef.T_ASPIR) {
            double atk = Math.min(0.014, d * 0.3), rel = Math.min(0.02, d * 0.2);
            if (a < atk) return (a / atk) * sg.ph.gain;
            if (a > d - rel) return Math.max(0, (d - a) / rel) * sg.ph.gain;
            return sg.ph.gain;
        }
        // legato joins keep their level: a long release followed by a fresh attack punched a
        // hole in the middle of every phrase
        double atk = Math.min(sg.legatoIn ? 0.010 : 0.02, d * 0.15);
        double rel = Math.min(sg.legatoOut ? 0.018 : 0.06, d * 0.25);
        // smoothstep instead of a straight line: a linear ramp leaves a corner in the amplitude
        // envelope, and a corner is a broadband click. It is also what makes an attack read as
        // "gated/robotic" rather than sung - real notes swell and fall along a curve.
        if (a < atk) { double x = a / atk; return x * x * (3.0 - 2.0 * x) * sg.ph.gain; }
        if (a > d - rel) { double x = Math.max(0.0, (d - a) / rel); return x * x * (3.0 - 2.0 * x) * sg.ph.gain; }
        return sg.ph.gain;
    }

    static void addBreathSounds(float[] out, List<Seg> segs, int fs, VoiceModel vm) {
        Noise nz = new Noise(12345);
        for (int k = 1; k < segs.size(); k++) {
            Seg prev = segs.get(k - 1), cur = segs.get(k);
            int gap = cur.s0 - prev.s1;
            if (gap > (int) (0.18 * fs)) {
                int len = Math.min((int) (0.12 * fs), gap);
                int st = cur.s0 - len;
                if (st < 0) continue;
                for (int i = 0; i < len; i++) {
                    int idx = st + i;
                    if (idx < 0 || idx >= out.length) continue;      // segments may reach past the buffer
                    double e = Math.sin(Math.PI * i / len);
                    double amount = vm.breathSoundAmount + (vm.neuralBank ? (vm.neuralParams.breath - 0.5) * 0.2 : 0);
                    out[idx] += (float) (nz.next() * e * e * 0.018 * Math.min(0.6, Math.max(0, amount)));
                }
            }
        }
    }

    // ------------------------------------------------------------------ pitch

    static double pitchHz(Song song, Part part, List<Note> notes, VoiceModel vm, double sec) {
        long absTick = TimeUtil.secToTick(song, sec);
        // control curves are stored in absolute track ticks, so this is the same value
        long localTick = absTick;
        Note cur = null;
        int ci = -1;
        for (int i = 0; i < notes.size(); i++) {
            Note nt = notes.get(i);
            double a = TimeUtil.tickToSec(song, nt.pos);
            double b = TimeUtil.tickToSec(song, nt.pos + nt.dur);
            if (sec >= a && sec < b) { cur = nt; ci = i; break; }
            if (a <= sec) { cur = nt; ci = i; }
        }
        if (cur == null) { cur = notes.get(0); ci = 0; }

        double a = TimeUtil.tickToSec(song, cur.pos);
        double f = keyHz(cur.key);

        Note prev = ci > 0 ? notes.get(ci - 1) : null;
        double npPitch = vm.neuralBank ? vm.neuralParams.pitch : 0.5;
        double npVib = vm.neuralBank ? vm.neuralParams.vibrato : 0.5;
        double porMs = param(part, "POR", localTick, 64) / 127.0 * 110.0
                * (vm.neuralBank ? (0.75 + 0.5 * npPitch) : 1.0);
        if (prev != null && sec >= a) {
            double pe = TimeUtil.tickToSec(song, prev.pos + prev.dur);
            if (a - pe <= 0.06 && porMs > 3) {       // also glide across small gaps
                double prog = (sec - a) / (porMs / 1000.0);
                if (prog < 1.0) {
                    double from = keyHz(prev.key), target = keyHz(cur.key);
                    f = from + (target - from) * clamp(prog, 0, 1);
                }
            }
        }

        // vibrato: <seq id="vibDep"/"vibRate"> curves (absolute ticks) win over the vibType preset
        double vibDepth = noteSeq(cur, "vibDep", absTick, -1);
        double vibRate = noteSeq(cur, "vibRate", absTick, -1);
        double vibType = cur.st("vibType", 0);
        double delayCents = -1;
        if (vibDepth < 0) {
            switch ((int) vibType) {
                case 1: vibDepth = 90; vibRate = 92; break;   // Extreme
                case 2: vibDepth = 40; vibRate = 108; break;  // Fast
                case 3: vibDepth = 25; vibRate = 46; break;   // Slight
                case 0:
                default: vibDepth = 0; vibRate = 64; break;   // Normal = no automatic vibrato
            }
        }
        if (vibRate < 0) vibRate = 64;
        double vibScale = param(part, "VIB", localTick, 64) / 64.0;
        double depthCents = vibDepth > 0.5 ? Math.pow(vibDepth / 127.0, 1.5) * 120.0 : 0.0;
        if (vm.vibratoDepthCents > depthCents) depthCents = vm.vibratoDepthCents;
        // A perfectly steady, perfectly in-tune tone is exactly what makes a synthesizer sound
        // electronic. Real singing always carries a little vibrato, so a note with no vibrato data
        // gets a natural default: about 22 cents at 5.3 Hz, after a 0.22 s delay and a 0.3 s fade,
        // so short notes stay steady and long ones bloom. VIB=0 still switches it off completely.
        boolean explicitVib = depthCents > 0.5;
        if (!explicitVib) {
            depthCents = 22.0;
            if (vibRate < 0) vibRate = 41;        // 4 + (41/127)*4 = 5.3 Hz
        }
        if (vm.neuralBank) depthCents *= 0.65 + 0.9 * npVib;
        depthCents *= clamp(vibScale, 0, 2.0);
        if (depthCents > 0.5 && sec >= a) {
            double ta = sec - a;
            double rate = 4.0 + (vibRate / 127.0) * 4.0;
            double delay = delayCents < 0 ? (explicitVib ? 0.18 : 0.22) : delayCents;
            double fade = clamp((ta - delay) / 0.25, 0, 1);
            f *= Math.pow(2, (depthCents * fade * Math.sin(2 * Math.PI * rate * ta)) / 1200.0);
        }

        // PIT is a 14-bit bend (-8192..8191) scaled by PBS semitones (docs/vsqx-format-spec.md §4.4)
        double cents = (pitCents(part, cur, localTick) / 8192.0) * pbsRange(part, localTick) * 100.0;
        if (vm.neuralBank) cents *= 0.8 + 0.9 * npPitch;
        f *= Math.pow(2, cents / 1200.0);
        return f;
    }

    /** per-note <seq> curve lookup; ticks are absolute, stored note curves are absolute too */
    /** log-frequency interpolation of a grid curve */
    static double gridInterp(double[] f, double[] v, double x) {
        int n = Math.min(f.length, v.length);
        if (n == 0) return -90;
        if (x <= f[0]) return v[0];
        if (x >= f[n - 1]) return v[n - 1];
        int lo = 0, hi = n - 1;
        while (hi - lo > 1) { int m = (lo + hi) >>> 1; if (f[m] <= x) lo = m; else hi = m; }
        double t = Math.log(x / f[lo]) / Math.log(f[hi] / f[lo]);
        return v[lo] + (v[hi] - v[lo]) * t;
    }

    /**
     * Experimental neural envelope: predict a full harmonic grid for a voiced phoneme. Returns
     * null when the model is off/unknown so the caller falls back to the measured band lookup.
     */
    private static boolean neuralLogged;

    private static boolean SAMPLED_LOGGED;

    /** Two independent reusable bands: current and next overlap during coarticulation. */
    private static final ThreadLocal<NeuralBandScratch> NEURAL_BANDS = new ThreadLocal<NeuralBandScratch>() {
        protected NeuralBandScratch initialValue() { return new NeuralBandScratch(); }
    };
    public static volatile long neuralPredictionCount = 0;
    private static final class NeuralBandScratch {
        final VoiceModel.HarmonicBand current = new VoiceModel.HarmonicBand();
        final VoiceModel.HarmonicBand next = new VoiceModel.HarmonicBand();
        double[] currentMeasured = new double[0];
        double[] nextMeasured = new double[0];
        final NeuralBandCache currentCache = new NeuralBandCache();
        final NeuralBandCache nextCache = new NeuralBandCache();
        void reset() { currentCache.invalidate(); nextCache.invalidate(); }
        void ensure(int n) {
            if (current.db == null || current.db.length != n) current.db = new double[n];
            if (next.db == null || next.db.length != n) next.db = new double[n];
            if (currentMeasured.length != n) currentMeasured = new double[n];
            if (nextMeasured.length != n) nextMeasured = new double[n];
        }
    }

    private static final class NeuralBandCache {
        String sym = "";
        int tick = -1000000;
        double f0, dyn, pos;
        boolean valid;
        void invalidate() { valid = false; sym = ""; tick = -1000000; }
    }

    private static VoiceModel.HarmonicBand neuralBand(VoiceModel vm, String sym, double f0,
                                                      double dyn, double pos,
                                                      VoiceModel.HarmonicBand out, double[] measured,
                                                      NeuralBandCache cache, int tick) {
        if (vm.neural == null || !vm.neuralEnabled || sym == null || !vm.neural.hasSymbol(sym)) return null;
        // The take's own drift is damped on the MEASURED path (see steadyCurve). The same
        // contraction was tried here and measured WORSE: the neural prediction cancels most of the
        // recorded drift by itself (rendered drift 0.8 dB/note), and squashing its position broke
        // that cancellation (1.7 dB) and moved a@440 F2 from 1320 to 1760 Hz. Do not reintroduce it.
        if (!neuralLogged) {
            neuralLogged = true;
            android.util.Log.i("V4Tune", "neural voice active: " + vm.id + " first=" + sym);
        }
        if (!isVoiced(PhonemeTable.getOrDefault(sym))) return null;
        VoiceModel.HarmonicBand b = out;
        b.f0 = f0;
        b.dyn = dyn;
        if (cache.valid && sym.equals(cache.sym) && tick - cache.tick < 4
                && Math.abs(f0 - cache.f0) < cache.f0 * 0.015
                && Math.abs(dyn - cache.dyn) < 0.025
                && Math.abs(pos - cache.pos) < 0.035) return b;
        neuralPredictionCount++;
        if (!vm.neural.predictForGrid(sym, f0, dyn, pos, vm.harmonicFreqs, b.db)) return null;
        // v9.3.2: keep part of the singer's own measured envelope. The neural model generalises
        // across f0/position but a little measured detail preserves the individual formants that
        // make a singer recognisable, which is exactly where a small on-device model is weakest.
        double mix = (vm.neuralParams == null) ? 0.6 : vm.neuralParams.mix;
        if (mix < 0.999) {
            VoiceModel.HarmonicBand m = vm.bandFor(sym, f0, dyn);
            if (m != null) {
                m.curveAt(pos, measured);
                for (int k = 0; k < b.db.length; k++) {
                    double v = measured[k];
                    if (v < -90) v = -90; else if (v > 6) v = 6;
                    b.db[k] = b.db[k] * mix + v * (1.0 - mix);
                }
            }
        }
        cache.sym = sym; cache.f0 = f0; cache.dyn = dyn; cache.pos = pos;
        cache.tick = tick; cache.valid = true;
        return b;
    }

    /** phoneme types that carry a measurable harmonic (pitched) spectrum */
    static boolean isVoiced(PhonemeDef ph) {
        int t = ph.type;
        return t == PhonemeDef.T_VOWEL || t == PhonemeDef.T_NASAL
                || t == PhonemeDef.T_LIQUID || t == PhonemeDef.T_GLIDE;
    }

    static double noteSeq(Note n, String id, long absTick, double dflt) {
        ControlCurve c = n.ctrls.get(id);
        if (c == null || c.isEmpty()) return dflt;
        return c.valueAt(absTick);
    }

    static double pitCents(Part part, Note n, long localTick) {
        ControlCurve nc = n.ctrls.get("PIT");
        if (nc != null && !nc.isEmpty()) return nc.valueAt(localTick - n.pos);
        ControlCurve pc = part.ctrlOrNull("PIT");
        if (pc != null && !pc.isEmpty()) return pc.valueAt(localTick);
        return 0;
    }

    static double pbsRange(Part part, long tick) {
        ControlCurve c = part.ctrlOrNull("PBS");
        if (c == null || c.isEmpty()) return 2.0;
        return Math.max(0.01, c.valueAt(tick));
    }

    static double keyHz(int key) { return 440.0 * Math.pow(2, (key - 69) / 12.0); }
}
