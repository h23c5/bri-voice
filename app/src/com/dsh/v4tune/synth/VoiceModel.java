package com.dsh.v4tune.synth;

import java.util.LinkedHashMap;

/**
 * A built-in singer ("歌姬"). Purely parametric: no sampled voicebank data is bundled.
 * Formant targets come from PhonemeTable and are scaled by the values below.
 */
public class VoiceModel {
    public String id = "";
    public String name = "";          // display name, e.g. 洛天依 V4 萌
    public String nameEn = "";
    public String nameJa = "";
    public int lang = 2;              // 0 = JPN, 1 = ENG, 2 = CHN

    /**
     * The voicebank name in the language the UI is currently using, falling back to whatever the
     * pack does provide. Packs made before the Japanese name existed simply return the base name.
     *
     * @param uiLang 0 = Chinese, 1 = English, 2 = Japanese (same numbering as {@code i18n.L})
     */
    public String nameFor(int uiLang) {
        String v = null;
        if (uiLang == 1) v = nameEn;
        else if (uiLang == 2) v = nameJa;
        if (v == null || v.trim().isEmpty()) v = (uiLang == 1) ? (nameJa != null && !nameJa.trim().isEmpty() ? nameJa : name) : name;
        if (v == null || v.trim().isEmpty()) v = nameEn;
        return (v == null || v.trim().isEmpty()) ? id : v;
    }
    public String compID = "";        // id written into vsqx vVoice/compID (informational)

    /** vocal tract length scaling applied to every formant (1.0 = the reference table) */
    public double formantScale = 1.0;
    public double f1Mul = 1.0, f2Mul = 1.0, f3Mul = 1.0, f4Mul = 1.0, f5Mul = 1.0;
    /** spectral tilt bias, -1..1 (negative = darker) */
    public double tiltBias = 0.0;
    /** default breathiness added on top of BRE, 0..1 */
    public double breathBias = 0.0;
    /** glottal open-quotient bias, -0.2..0.2 */
    public double oqBias = 0.0;
    /** default vibrato used when the note has none: rate Hz, depth in cents */
    public double vibratoRate = 5.5;
    public double vibratoDepthCents = 0.0;
    public double vibratoDelayMs = 250;
    /** overall level trim */
    public double gain = 1.0;
    /** gentle fixed EQ shelf to give the voice its identity: {freqHz, gainDb} pairs, applied as a 1st order shelf chain */
    public double[] shelfFreqs = new double[0];
    public double[] shelfGains = new double[0];
    /** consonant strength multiplier (singer articulates more/less) */
    public double consonantGain = 1.0;
    /** breath noise level at phrase starts/ends */
    public double breathSoundAmount = 0.35;
    public String description = "";

    /** optional per-phoneme formant overrides: symbol -> {f1,f2,f3} absolute Hz */
    public final LinkedHashMap<String, double[]> overrides = new LinkedHashMap<String, double[]>();

    /**
     * Measured harmonic voice data (v4voice/2 packs): the shared log-spaced frequency grid (Hz)
     * plus, per CHN phoneme symbol, one or more spectral bands taken from the real voicebank
     * FRM2 frames. {@code db[i]} are the harmonic magnitudes (dB, relative) at
     * {@code harmonicFreqs[i]}; a note picks the band whose f0 is closest.
     */
    public double[] harmonicFreqs = new double[0];
    public final LinkedHashMap<String, HarmonicBand[]> harmonics =
            new LinkedHashMap<String, HarmonicBand[]>();

    public static class HarmonicBand {
        public double f0;          // centre f0 of the frames this band was measured from
        public double[] db;        // same length as harmonicFreqs, relative dB (max = 0)
        public double dyn = 0.5;   // loudness variant: 0 = softest, 1 = loudest (measured, see the converter)
        /** real consecutive FRM2 frames of this cell (each a dB curve on the shared grid), or null */
        public double[][] seq;
        /** relative level of each frame in {@link #seq}, dB (measured swell of the original take) */
        public double[] lvl;

        /** interpolated frame curve at a position 0..1 across the note, or the mean curve when absent */
        public double[] curveAt(double pos, double[] out) {
            if (seq == null || seq.length < 2) {
                int n = Math.min(out.length, db.length);
                for (int i = 0; i < out.length; i++) out[i] = (i < n) ? db[i] : -90.0;
                return out;
            }
            double f = (pos < 0 ? 0 : (pos > 1 ? 1 : pos)) * (seq.length - 1);
            int i0 = (int) f;
            if (i0 > seq.length - 2) i0 = seq.length - 2;
            double w = f - i0;
            double[] a = seq[i0], b = seq[i0 + 1];
            for (int k = 0; k < out.length; k++) {
                double va = (k < a.length) ? a[k] : -90.0;
                double vb = (k < b.length) ? b[k] : va;
                out[k] = va + (vb - va) * w;
            }
            return out;
        }

        /** cached steady (median) shape of {@link #seq}; see Renderer.steadyCurve */
        private double[] steady;

        /**
         * Median envelope over the middle of the recorded take.
         * {@link #curveAt} replays the take's OWN within-note drift: one recording moves the
         * 500-1200 Hz region by up to 25 dB across a single note, and every note inherits it as
         * if it were the phoneme. The steady shape is what the phoneme actually sounds like; the
         * drift is session noise and is damped by {@code Renderer.steadyCurve}.
         */
        public double[] steadyShape() {
            if (steady != null) return steady;
            int n = (db != null) ? db.length : 0;
            if (n == 0 || seq == null || seq.length < 3) {
                steady = (db != null) ? db.clone() : new double[0];
                return steady;
            }
            final int steps = 11;
            double[][] vals = new double[steps][];
            double[] col = new double[steps];
            // Anchor on the EARLY body, not the middle of the take: the drift here is a monotone
            // decay (the 600-1200 Hz region loses ~20 dB across the note), so a median over the
            // whole note would hand back the dark end and the vowel would sound duller than the
            // onset the listener just heard. Positions just after the onset are where the vowel
            // is most itself; the steady shape is taken from there.
            for (int i = 0; i < steps; i++) vals[i] = curveAt(0.12 + 0.04 * i, new double[n]);
            double[] acc = new double[n];
            for (int k = 0; k < n; k++) {
                for (int i = 0; i < steps; i++) col[i] = vals[i][k];
                java.util.Arrays.sort(col);
                acc[k] = col[steps / 2];
            }
            steady = acc;
            return steady;
        }

        /** relative frame level (dB) at a position 0..1 across the note */
        public double levelAt(double pos) {
            if (lvl == null || lvl.length == 0) return 0.0;
            if (lvl.length == 1) return lvl[0];
            double f = (pos < 0 ? 0 : (pos > 1 ? 1 : pos)) * (lvl.length - 1);
            int i0 = (int) f;
            if (i0 > lvl.length - 2) i0 = lvl.length - 2;
            double w = f - i0;
            return lvl[i0] + (lvl[i0 + 1] - lvl[i0]) * w;
        }
    }

    /** optional experimental neural spectral model trained on this pack's measured harmonics */
    public NeuralSpectrum neural;
    /** when true and {@link #neural} is loaded, the renderer uses predicted envelopes */
    public boolean neuralEnabled;
    /** true when {@link #neural} is the shared universal model rather than a fine-tuned one */
    public boolean neuralFromUniversal;
    /** true for a .v4neural pack: this singer is always driven by the BriNeting engine */
    public boolean neuralBank;
    /** true for a .v4stick pack: this singer is driven by the BriStick vocal-fold model */
    public boolean stickBank;
    /** trained BriStick fold parameters, null until the pack was trained (or was born from one) */
    public StickParams stick;

    /**
     * BriStick vocal-fold parameters (see {@code StickVoice}). Every value is dimensionless and is
     * learned by {@code StickTrainer} so that the model's timbre matches the pack's own samples.
     */
    public static class StickParams {
        public double pressure = 0.10;   // subglottal pressure
        public double tension = 1.0;     // natural-frequency trim
        public double massRatio = 0.16;  // upper/lower mass ratio
        public double stiffRatio = 2.2;  // upper-mode stiffness ratio
        public double coupling = 0.80;   // mass coupling stiffness
        public double damp1 = 0.06;      // damping of the lower mode
        public double damp2 = 0.10;      // damping of the upper mode
        public double asymmetry = 0.12;  // glottal left/right asymmetry
        public double leak = 0.05;       // static flow bias (breath)
        public double balance = 0.0;     // dB of gain above 250 Hz (spectral balance)

        /** how many training rounds produced these values, and the alignment error at the end */
        public int rounds;
        public double errorDb = -1.0;

        public void clampAll() {
            pressure = clamp(pressure, 0.10, 0.02, 0.30);
            tension = clamp(tension, 1.0, 0.80, 1.25);
            massRatio = clamp(massRatio, 0.16, 0.04, 0.45);
            stiffRatio = clamp(stiffRatio, 2.2, 0.8, 4.0);
            coupling = clamp(coupling, 0.80, 0.20, 1.60);
            damp1 = clamp(damp1, 0.06, 0.02, 0.35);
            damp2 = clamp(damp2, 0.10, 0.02, 0.35);
            asymmetry = clamp(asymmetry, 0.12, 0.0, 0.6);
            leak = clamp(leak, 0.05, 0.0, 0.40);
            balance = clamp(balance, 0.0, StickVoice.BAL_LO, StickVoice.BAL_HI);
            if (rounds < 0) rounds = 0;
        }

        private static double clamp(double v, double dflt, double lo, double hi) {
            if (Double.isNaN(v)) return dflt;
            if (v < lo) return lo;
            if (v > hi) return hi;
            return v;
        }
    }

    /** true when this singer should be driven by the BriStick fold model right now */
    public boolean stickActive() {
        return stickBank;
    }
    /** true when the neural weights travelled inside the .v4voice zip (custom voicebanks) */
    public boolean neuralEmbedded;

    /** optional character art carried by a custom voicebank (PNG bytes), null when absent */
    public byte[] characterPng;
    /** raw WAV takes carried by a custom voicebank: file name -> bytes, empty for normal packs */
    public final LinkedHashMap<String, byte[]> sampleWavs = new LinkedHashMap<String, byte[]>();
    /** recording-session metadata (record.json) written by the in-app record wizard, null for imported packs */
    public String recordJson;

    /** sampled neural acoustic model trained from the raw takes (v11.1), null for banks without one */
    public SampleNet.Model sampleNet;
    /** serialized SampleNet, kept so the pack can carry the trained weights */
    public byte[] sampleNetBytes;

    /** XStudio-style voicebank controls, all 0..1 with 0.5 neutral */
    public NeuralParams neuralParams = new NeuralParams();

    public static class NeuralParams {
        public double breath = 0.5;      // 气息：气声与起音柔和度
        public double tension = 0.5;     // 张力：声门闭合与明亮度
        public double brightness = 0.5;  // 明亮：高频倾斜
        public double nasality = 0.35;   // 鼻音：鼻腔共鸣
        public double clarity = 0.65;    // 吐字：辅音清晰度
        public double vibrato = 0.5;     // 颤音深度
        public double dynamics = 0.6;    // DYN 响应
        public double pitch = 0.6;       // PIT/PBS 响应
        public double mix = 0.6;         // 神经频谱占比：其余来自声库实测包络

        public void clampAll() {
            breath = clamp01(breath); tension = clamp01(tension);
            brightness = clamp01(brightness); nasality = clamp01(nasality);
            clarity = clamp01(clarity); vibrato = clamp01(vibrato);
            dynamics = clamp01(dynamics); pitch = clamp01(pitch);
            mix = clamp01(mix);
        }

        public void copyFrom(NeuralParams o) {
            if (o == null) return;
            breath = o.breath; tension = o.tension; brightness = o.brightness;
            nasality = o.nasality; clarity = o.clarity; vibrato = o.vibrato;
            dynamics = o.dynamics; pitch = o.pitch; mix = o.mix;
            clampAll();
        }

        private static double clamp01(double v) {
            if (Double.isNaN(v)) return 0.5;
            return v < 0 ? 0 : (v > 1 ? 1 : v);
        }
    }

    /** true when rendering should use the BriNeting envelopes right now */
    public boolean neuralActive() {
        return neuralEnabled && neural != null;
    }

    /** optional measured fricative noise spectra (same grid as harmonicFreqs) */
    public double[] noiseFreqs = new double[0];
    public final LinkedHashMap<String, double[]> noiseDb = new LinkedHashMap<String, double[]>();

    /** nearest measured band for a note pitch, or null when this voice has no data for the symbol */
    public HarmonicBand bandFor(String symbol, double f0) {
        return bandFor(symbol, f0, 0.5);
    }

    /**
     * Pick the measured spectrum for a phoneme at a pitch AND a dynamic.
     *
     * <p>A voicebank stores frames at many loudness levels and the spectrum really changes with
     * effort, so each pitch band is stored as up to three loudness variants (dyn 0 / 0.5 / 1).
     * We first choose the pitch band closest to the note's f0 and then, among the variants that
     * share that f0, the one whose measured loudness matches the note's DYN. That is why moving
     * the DYN curve now changes the timbre and not only the level.</p>
     */
    public HarmonicBand bandFor(String symbol, double f0, double dyn) {
        HarmonicBand[] bs = harmonics.get(symbol);
        if (bs == null || bs.length == 0) return null;
        HarmonicBand near = bs[0];
        double bd = Math.abs(Math.log(Math.max(1e-6, near.f0) / f0));
        for (int i = 1; i < bs.length; i++) {
            double d = Math.abs(Math.log(Math.max(1e-6, bs[i].f0) / f0));
            if (d < bd) { bd = d; near = bs[i]; }
        }
        HarmonicBand best = near;
        double bdd = Math.abs(near.dyn - dyn);
        for (int i = 0; i < bs.length; i++) {
            if (Math.abs(Math.log(Math.max(1e-6, bs[i].f0) / Math.max(1e-6, near.f0))) > 0.02) continue;
            double d = Math.abs(bs[i].dyn - dyn);
            if (d < bdd) { bdd = d; best = bs[i]; }
        }
        return best;
    }

    public double[] override(String sym) { return overrides.get(sym); }
}
