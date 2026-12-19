package com.dsh.v4tune.synth;

import com.dsh.v4tune.phoneme.PhonemeDef;
import com.dsh.v4tune.phoneme.PhonemeTable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Trains a {@link StickVoice} (the BriStick vocal-fold model) so that its sound matches the
 * samples a voicebank was built from.
 *
 * <p>The target is the pack's own measurement: {@link VoiceModel#harmonicFreqs} plus one
 * {@link VoiceModel.HarmonicBand} per phoneme, taken from the real takes. A candidate parameter
 * set is rendered through the same signal path the app uses at play time (two-mass source into
 * the Klatt cascade with that phoneme's formants), analysed with an FFT, and compared to the
 * stored band after removing level and tilt - so the trainer learns the COLOUR of the singer,
 * not how loud the take happened to be.</p>
 *
 * <p>Search is deterministic coordinate descent: one epoch tries every parameter up and down by
 * the current step, keeps whatever lowers the error, and halves the step when none helps. There
 * is no randomness, so the same pack always trains to the same numbers and a probe can assert
 * them.</p>
 *
 * <p>The UI drives it: {@link #epoch()} does exactly one round, which is what lets the app run 30
 * rounds on its own and then ask the singer whether to keep going.</p>
 */
public final class StickTrainer {

    /** Analysis FFT size (a 93 ms window at 44.1 kHz). */
    public static final int FFT = 4096;
    /** Render length used for one probe (seconds). */
    private static final double PROBE_SEC = 0.42;
    private static final int SR = 44100;
    /** Ignore grid points quieter than this in the target (they are the noise floor). */
    private static final double FLOOR_DB = -55.0;
    /** Highest grid point the fit scores: above it the rendered pulse train sits on its own floor. */
    private static final double MAX_HZ = 5000.0;
    /** Grid points below this fraction of f0 carry no harmonic (the band value there is leakage). */
    private static final double F0_FLOOR = 0.85;
    /** A scored target point must be within this many dB of the band peak. */
    private static final double REL_FLOOR_DB = -40.0;
    /** Half width (in grid points) of the envelope smoothing applied to the render. */
    static final int SMOOTH_HALF = 2;

    private final VoiceModel vm;
    private final String phoneme;
    private final List<double[]> targets = new ArrayList<double[]>();
    private final double[] grid;
    private final int[] indices;
    private final double f0;

    // live parameter vector (same order as apply/read)
    private double[] p = new double[]{0.10, 1.0, 0.16, 2.2, 0.80, 0.06, 0.10, 0.12, 0.05, 0.0};
    private double[] step = new double[]{0.012, 0.020, 0.020, 0.12, 0.08, 0.006, 0.008, 0.03, 0.012, 3.0};
    private static final double[] LO = {0.02, 0.80, 0.04, 0.8, 0.20, 0.02, 0.02, 0.0, 0.0, StickVoice.BAL_LO};
    private static final double[] HI = {0.30, 1.25, 0.45, 4.0, 1.60, 0.35, 0.35, 0.6, 0.40, StickVoice.BAL_HI};
    private static final String[] NAME = {"pressure", "tension", "massRatio", "stiffRatio",
            "coupling", "damp1", "damp2", "asymmetry", "leak", "balance"};

    private int round;
    private double error = -1.0;
    private double bestError = Double.MAX_VALUE;
    private String status = "";

    private StickTrainer(VoiceModel vm, String phoneme) {
        this.vm = vm;
        this.phoneme = phoneme;
        this.grid = vm.harmonicFreqs;
        VoiceModel.HarmonicBand[] bands = vm.harmonics.get(phoneme);
        double f = 220.0;
        if (bands != null && bands.length > 0 && bands[0].f0 > 60.0 && bands[0].f0 < 900.0) f = bands[0].f0;
        this.f0 = f;
        // one loudness variant is enough for the colour fit
        if (bands != null) {
            for (VoiceModel.HarmonicBand b : bands) {
                if (b == null || b.db == null) continue;
                targets.add(b.db.clone());
                break;
            }
        }
        int n = 0;
        if (!targets.isEmpty()) {
            double[] t = targets.get(0);
            int[] idx = new int[grid.length];
            for (int i = 0; i < grid.length; i++) {
                if (grid[i] < F0_FLOOR * f) continue;   // below the fundamental: no harmonic there
                if (grid[i] > MAX_HZ) continue;         // above the bandwidth the source can reach
                if (t[i] <= REL_FLOOR_DB) continue;     // the take's own floor, not the voice
                idx[n++] = i;
            }
            this.indices = java.util.Arrays.copyOf(idx, n);
        } else {
            this.indices = new int[0];
        }
        for (int i = 0; i < targets.size(); i++) targets.set(i, shapeOn(targets.get(i), indices));
    }

    /**
     * @return a trainer for this pack, or null when the pack carries no measured vowel to align to
     *         (a plain parametric pack has nothing to train against).
     */
    public static StickTrainer create(VoiceModel vm) {
        if (vm == null || vm.harmonicFreqs == null || vm.harmonicFreqs.length < 8) return null;
        String sym = null;
        for (String cand : new String[]{"a", "i", "u", "e", "o", "A", "I"}) {
            if (vm.harmonics.containsKey(cand)) { sym = cand; break; }
        }
        if (sym == null) {
            for (String cand : vm.harmonics.keySet()) {
                VoiceModel.HarmonicBand[] bs = vm.harmonics.get(cand);
                if (bs != null && bs.length > 0) { sym = cand; break; }
            }
        }
        if (sym == null) return null;
        StickTrainer t = new StickTrainer(vm, sym);
        return t.indices.length >= 8 ? t : null;
    }

    public String phoneme() { return phoneme; }
    public int round() { return round; }
    public double error() { return error; }
    public double bestError() { return bestError; }
    public String status() { return status; }

    /** Current parameters as a copy: {pressure, tension, massRatio, stiffRatio, coupling, damp1, damp2, asymmetry, leak, balance}. */
    public double[] params() { return p.clone(); }
    public static String[] paramNames() { return NAME.clone(); }

    /**
     * Removes the mean of the scored points from both the target and the render, so the fit is about
     * colour (which the source-filter model controls) and not about absolute level (which it does
     * not). The mean is taken over the same points that are scored, otherwise the two sides keep a
     * constant offset whenever the scored band is narrower than the grid.
     */
    static double[] shapeOn(double[] db, int[] idx) {
        double[] out = db.clone();
        if (idx.length == 0) return out;
        double mean = 0;
        for (int i : idx) mean += db[i];
        mean /= idx.length;
        for (int i = 0; i < out.length; i++) out[i] -= mean;
        return out;
    }

    /** Renders one probe with the current parameters and returns its dB curve on the pack grid. */
    private double[] renderProbe() {
        return shapeOn(renderPackCurve(vm, phoneme, f0, p, true), indices);
    }

    /**
     * Renders one probe through the glottal source + formant cascade and returns the spectrum on the
     * pack grid, peak-normalised to 0 dB (the pack's own convention) and not yet mean-removed.
     *
     * @param harmonicEnvelope when true each grid point takes the peak of the harmonic nearest to it.
     *        The pack band is a harmonic envelope while this render is a pulse train: sampling the
     *        interpolated FFT at an arbitrary grid frequency lands between harmonics and reads a null
     *        (60/85/122 Hz on a 143 Hz take read around -55 dB that way), which the fit then chases as
     *        if the source had no low end. Max over one harmonic spacing makes both sides the same
     *        kind of measurement.
     */
    static double[] renderPackCurve(VoiceModel vm, String phoneme, double f0, double[] q,
                                    boolean harmonicEnvelope) {
        return renderPackCurve(vm, phoneme, f0, q, harmonicEnvelope, SMOOTH_HALF);
    }

    static double[] renderPackCurve(VoiceModel vm, String phoneme, double f0, double[] q,
                                    boolean harmonicEnvelope, int smoothHalf) {
        StickVoice sv = new StickVoice();
        sv.setSampleRate(SR);
        apply(sv, q);
        sv.reset();
        int n = (int) (PROBE_SEC * SR);
        double[] buf = new double[n];
        // pitch: the band's own f0, so the harmonic spacing in the analysis matches the take
        double pitch = f0;
        if (!(pitch > 60.0) || pitch > 900.0) pitch = 220.0;

        PhonemeDef ph = PhonemeTable.getOrDefault(phoneme);
        FormantFilter ff = new FormantFilter();
        ff.setSampleRate(SR);
        for (int k = 0; k < 5; k++) {
            ff.setFormant(k, Renderer.formantOf(ph, k, vm), Renderer.bwOf(ph, k));
        }
        ff.setFricGain(0.0);
        ff.setTilt(0.0);
        ff.setZero(0, 0, 0);
        ff.setZero(1, 0, 0);
        for (int i = 0; i < n; i++) buf[i] = ff.filter(sv.sample(pitch), 0.0f);

        // analyse the middle of the probe (skip the attack)
        int start = n / 4;
        int len = Math.min(FFT, n - start);
        double[] re = new double[FFT], im = new double[FFT];
        for (int i = 0; i < len; i++) {
            double w = 0.5 - 0.5 * Math.cos(2.0 * Math.PI * i / (len - 1));
            re[i] = buf[start + i] * w;
        }
        fft(re, im);
        int bins = FFT / 2 + 1;
        double[] magDb = new double[bins];
        for (int i = 0; i < bins; i++) {
            double m = Math.sqrt(re[i] * re[i] + im[i] * im[i]);
            magDb[i] = 20.0 * Math.log10(Math.max(1.0e-9, m));
        }
        double[] gr = vm.harmonicFreqs;
        double[] out = new double[gr.length];
        double binHz = (double) SR / FFT;
        if (harmonicEnvelope) {
            int half = Math.max(1, (int) Math.round(0.5 * pitch / binHz));
            for (int i = 0; i < gr.length; i++) {
                int c = (int) Math.round(gr[i] / binHz);
                int lo = c - half, hi = c + half;
                if (lo < 1) lo = 1;
                if (hi > bins - 1) hi = bins - 1;
                double best = -1.0e9;
                for (int b = lo; b <= hi; b++) if (magDb[b] > best) best = magDb[b];
                out[i] = best;
            }
            // The pack band is a smoothed envelope, while this curve is one peak per harmonic: a
            // single boosted harmonic is picked up by several neighbouring grid points and the
            // curve turns into 20 dB steps that no parameter can follow. A ~1/3 octave triangular
            // average over the (log-spaced) grid puts both sides on the same footing.
            double[] sm = new double[gr.length];
            for (int i = 0; i < gr.length; i++) {
                double acc = 0.0, wsum = 0.0;
                for (int j = -smoothHalf; j <= smoothHalf; j++) {
                    int k = i + j;
                    if (k < 0 || k >= gr.length) continue;
                    double w = 1.0 / (1.0 + Math.abs(j));
                    acc += out[k] * w;
                    wsum += w;
                }
                sm[i] = acc / wsum;
            }
            out = sm;
        } else {
            for (int i = 0; i < gr.length; i++) {
                double x = gr[i] / binHz;
                int i0 = (int) x;
                if (i0 < 0) i0 = 0;
                if (i0 > bins - 2) i0 = bins - 2;
                double w = x - i0;
                out[i] = magDb[i0] + (magDb[i0 + 1] - magDb[i0]) * w;
            }
        }
        // the render is in absolute FFT dB while the pack band is normalised to 0 dB at its peak
        double peak = -1.0e9;
        for (double v : out) if (v > peak) peak = v;
        for (int i = 0; i < out.length; i++) out[i] -= peak;
        return out;
    }

    /** Mean absolute shape error (dB) over the usable grid points, -1 when the render is silent. */
    private double errorOf(double[] candidate) {
        double peak = -1.0e9;
        for (double v : candidate) if (v > peak) peak = v;
        if (peak < -60.0) return 1.0e4;                       // did not oscillate: unusable
        double sum = 0;
        for (int i : indices) sum += Math.abs(candidate[i] - targets.get(0)[i]);
        return sum / Math.max(1, indices.length);
    }

    /**
     * Runs exactly one training round. Call {@link #epoch()} 30 times for the autonomous phase,
     * then once per user-confirmed round.
     *
     * @return the error after this round, in dB
     */
    public double epoch() {
        if (indices.length == 0) { status = "no target"; return error = -1; }
        round++;
        double best = errorOf(renderProbe());
        boolean improved = false;
        for (int k = 0; k < p.length; k++) {
            if (step[k] < 1.0e-5) continue;
            double base = p[k];
            for (int dir = -1; dir <= 1; dir += 2) {
                double v = base + dir * step[k];
                if (v < LO[k]) v = LO[k];
                if (v > HI[k]) v = HI[k];
                if (v == base) continue;
                p[k] = v;
                double e = errorOf(renderProbe());
                if (e < best - 1.0e-4) {
                    best = e;
                    improved = true;
                    base = v;
                } else {
                    p[k] = base;
                }
            }
            p[k] = base;
        }
        if (!improved) {
            for (int k = 0; k < step.length; k++) step[k] *= 0.5;
        }
        error = best;
        if (best < bestError) bestError = best;
        status = String.format(Locale.US, "round %d  err %.2f dB", round, best);
        applyToModel();
        return error;
    }

    private static void apply(StickVoice sv, double[] q) {
        sv.setPressure(q[0]);
        sv.setTension(q[1]);
        sv.setMassRatio(q[2]);
        sv.setStiffRatio(q[3]);
        sv.setCoupling(q[4]);
        sv.setDamping(q[5], q[6]);
        sv.setAsymmetry(q[7]);
        sv.setLeak(q[8]);
        sv.setBalanceDb(q[9]);
    }

    /** Writes the current parameters into the pack, so saving the voicebank keeps them. */
    public void applyToModel() {
        if (vm.stick == null) vm.stick = new VoiceModel.StickParams();
        VoiceModel.StickParams s = vm.stick;
        s.pressure = p[0];
        s.tension = p[1];
        s.massRatio = p[2];
        s.stiffRatio = p[3];
        s.coupling = p[4];
        s.damp1 = p[5];
        s.damp2 = p[6];
        s.asymmetry = p[7];
        s.leak = p[8];
        s.balance = p[9];
        s.rounds = round;
        s.errorDb = error;
    }

    /** Loads the parameters already stored in the pack, so a saved voice resumes where it stopped. */
    public void pullFromModel() {
        if (vm.stick == null) return;
        VoiceModel.StickParams s = vm.stick;
        p = new double[]{s.pressure, s.tension, s.massRatio, s.stiffRatio, s.coupling,
                s.damp1, s.damp2, s.asymmetry, s.leak, s.balance};
        round = s.rounds;
        error = s.errorDb;
        if (error >= 0) bestError = error;
    }

    /** One-line summary for the training dialog and for logs. */
    public String summary() {
        StringBuilder sb = new StringBuilder();
        sb.append("phoneme=").append(phoneme).append(" round=").append(round)
          .append(String.format(Locale.US, " err=%.2f dB", error));
        for (int i = 0; i < p.length; i++) {
            sb.append(' ').append(NAME[i]).append('=')
              .append(String.format(Locale.US, "%.3f", p[i]));
        }
        return sb.toString();
    }

    /** In-place iterative radix-2 FFT (forward, unnormalised). */
    static void fft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) {
            int bit = n >> 1;
            for (; (j & bit) != 0; bit >>= 1) j ^= bit;
            j ^= bit;
            if (i < j) {
                double t = re[i]; re[i] = re[j]; re[j] = t;
                t = im[i]; im[i] = im[j]; im[j] = t;
            }
        }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2.0 * Math.PI / len;
            double wr = Math.cos(ang), wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cr = 1.0, ci = 0.0;
                for (int k = 0; k < len / 2; k++) {
                    int a = i + k, b = i + k + len / 2;
                    double xr = re[b] * cr - im[b] * ci;
                    double xi = re[b] * ci + im[b] * cr;
                    re[b] = re[a] - xr;
                    im[b] = im[a] - xi;
                    re[a] += xr;
                    im[a] += xi;
                    double ncr = cr * wr - ci * wi;
                    ci = cr * wi + ci * wr;
                    cr = ncr;
                }
            }
        }
    }
}
