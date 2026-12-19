package com.dsh.v4tune.synth;

/**
 * BriStick: a vocal-fold source for the BriStick engine.
 *
 * <p>Unlike {@link VoiceSource}, which reads a precomputed Rosenberg/LF pulse table, this source
 * drives a <b>glottal area waveform</b> that is shaped by the folds' own mechanics - open quotient,
 * closure sharpness, left/right asymmetry, mucosal skew and subglottal pressure - and turns it into
 * flow with the Bernoulli law (flow leaves the glottis through the smallest area). The acoustic
 * source is the derivative of that flow, which is what the vocal tract is then excited with.</p>
 *
 * <p>Reference: the glottis model of Pink Trombone (Neil Thapen, MIT licensed, 2017) and the
 * body-cover description of the vocal folds in Titze, "Principles of Voice Production" (1994).
 * The area waveform is phase driven rather than integrated from a two-mass ODE: the ODE version
 * this class started as drifted onto its cover mode and sang a fifth off the note (measured 700 Hz
 * for a 220 Hz request), which is not acceptable for a singing engine. The parameters below still
 * describe the folds, and {@code StickTrainer} learns them from the pack's own samples.</p>
 *
 * <p>Every input is clamped, and a non-finite result resets the state instead of poisoning the
 * buffer.</p>
 */
public class StickVoice {
    /** A small interpolated phase table removes pow/sin/cos from the audio-rate loop. */
    private static final int AREA_TABLE_SIZE = 2048;
    private static final int FLOW_TABLE_SIZE = 1024;

    /** Fixed seed: reset() always restarts the same deterministic noise stream. */
    private static final long SEED = 0x5DEECE66DL;
    /** Aspiration noise level at breath = 1. */
    private static final double ASP_GAIN = 0.30;
    /** Output trim: brings a typical pressed voice to about 0.3 peak. */
    // Calibrated against the un-normalised Lingxi measured-band renderer (the older path hid a
    // 15.6 dB source deficit by normalising every finished song to an arbitrary peak).
    private static final double OUT_TRIM = 9.0;
    /**
     * Split frequency of the spectral-balance shelf. Below it the output is untouched, above it the
     * whole upper range is scaled by {@link #setBalanceDb}. The tract cascade has unity gain at DC
     * and its resonances peak tens of dB above that, so a fold model with no balance control can
     * only ever be far too bright: a measured take puts its strongest partial at the fundamental,
     * while the raw cascade puts it at F1. One dB value fixes that tilt, and it is a real property
     * of a voice (the same control every synth calls brightness or tilt).
     */
    private static final double BALANCE_HZ = 250.0;
    /**
     * Lip-radiation corner: one pole, +6 dB/octave below it, flat above. The first version used two
     * poles at 1.8 kHz, which is a 40 dB hole under the fundamental; a take whose loudest partial IS
     * the fundamental then could never be fitted (the trainer sat at 38 dB no matter what the folds
     * did). One pole is both the gentler and the physically right shape.
     */
    private static final double RAD_HZ = 500.0;
    /** Range of {@link #setBalanceDb}: the raw cascade can be tens of dB too bright. */
    public static final double BAL_LO = -36.0, BAL_HI = 12.0;

    // ---- trainable parameters (dimensionless; ranges match VoiceModel.StickParams) ----
    private double pressure = 0.10;   // subglottal pressure: level + spectral tilt
    private double tension = 1.0;     // folds' stiffness: narrower, brighter closed phase
    private double massRatio = 0.16;  // cover/body mass ratio: closure skew
    private double stiffRatio = 2.2;  // closure sharpness (higher = crisper release)
    private double coupling = 0.80;   // mucosal wave: how far the cover lags the body
    private double damp1 = 0.06;      // smoothing of the opening edge
    private double damp2 = 0.10;      // smoothing of the closing edge
    private double asymmetry = 0.12;  // left/right asymmetry (raises odd harmonics)
    private double leak = 0.05;       // constant leak flow (breath, subglottal leak)
    private double balanceDb = 0.0;   // gain above BALANCE_HZ in dB (spectral balance)

    private double sr = 44100.0;
    private double aspirationScale = 1.0;
    private double aspirationPole = Math.exp(-2.0 * Math.PI * 6000.0 / 44100.0);
    private double aspirationLp;
    private double radiationPole = Math.exp(-2.0 * Math.PI * RAD_HZ / 44100.0);
    private double pressureRoot = Math.sqrt(0.10);
    private final double[] areaTable = new double[AREA_TABLE_SIZE + 1];
    private final double[] flowTable = new double[FLOW_TABLE_SIZE + 1];
    private boolean areaTableDirty = true;
    private boolean flowTableDirty = true;
    private double phase = 0.0;
    private double flowPrev = 0.0;
    private boolean aspirationPost = false;
    private double aspirationPostGain = 0.10;
    private double aspirationPending;
    private double hp1, hpIn;
    private double balP = 0.0, balLp = 0.0, balG = 1.0;
    private final Noise noise = new Noise(SEED);

    public StickVoice() { }

    public void setSampleRate(double sr) {
        if (Double.isNaN(sr) || sr < 4000.0) sr = 44100.0;
        if (sr > 384000.0) sr = 384000.0;
        this.sr = sr;
        this.balP = Math.exp(-2.0 * Math.PI * BALANCE_HZ / sr);
        this.radiationPole = Math.exp(-2.0 * Math.PI * RAD_HZ / sr);
        updateAspirationPole();
    }

    /** Voiced aspiration control. A bounded low-pass keeps sample-rate white-noise edges from
     * being differentiated into isolated high-frequency impulses by the glottal flow derivative. */
    public void setAspiration(double scale, double cutoffHz) {
        aspirationScale = clamp(scale, 1.0, 0.0, 1.0);
        if (Double.isNaN(cutoffHz)) cutoffHz = 6000.0;
        aspirationCutoffHz = clamp(cutoffHz, 6000.0, 0.0, sr * 0.45);
        updateAspirationPole();
        if (aspirationScale <= 0.0) aspirationLp = 0.0;
    }

    /** Diagnostic/candidate path: add aspiration after the flow derivative instead of inside it. */
    public void setAspirationPost(boolean post, double gain) {
        aspirationPost = post;
        aspirationPostGain = (Double.isNaN(gain) || gain < 0.0) ? 0.0 : gain;
        aspirationPending = 0.0;
    }

    private double aspirationCutoffHz = 0.0;

    private void updateAspirationPole() {
        aspirationPole = (aspirationCutoffHz <= 0.0) ? 0.0
                : Math.exp(-2.0 * Math.PI * aspirationCutoffHz / sr);
    }

    public void setPressure(double p) {
        double value = clamp(p, 0.10, 0.02, 0.30);
        if (pressure != value) {
            pressure = value;
            pressureRoot = Math.sqrt(pressure);
            flowTableDirty = true;
        }
    }
    public void setTension(double t) { double v = clamp(t, 1.0, 0.80, 1.25); if (tension != v) { tension = v; areaTableDirty = true; } }
    public void setMassRatio(double b) { double v = clamp(b, 0.16, 0.04, 0.45); if (massRatio != v) { massRatio = v; areaTableDirty = true; } }
    public void setStiffRatio(double q) { double v = clamp(q, 2.2, 0.8, 4.0); if (stiffRatio != v) { stiffRatio = v; areaTableDirty = true; } }
    public void setCoupling(double c) { double v = clamp(c, 0.80, 0.20, 1.60); if (coupling != v) { coupling = v; areaTableDirty = true; } }
    public void setDamping(double d1, double d2) {
        double a = clamp(d1, 0.06, 0.02, 0.35), b = clamp(d2, 0.10, 0.02, 0.35);
        if (damp1 != a || damp2 != b) { damp1 = a; damp2 = b; areaTableDirty = true; }
    }
    public void setAsymmetry(double a) { double v = clamp(a, 0.12, 0.0, 0.6); if (asymmetry != v) { asymmetry = v; areaTableDirty = true; } }
    public void setLeak(double l) { leak = clamp(l, 0.05, 0.0, 0.40); }

    /**
     * Spectral balance: gain applied above {@link #BALANCE_HZ}, in dB. 0 leaves the source
     * untouched; negative darkens the voice, positive brightens it.
     */
    public void setBalanceDb(double db) {
        balanceDb = clamp(db, 0.0, BAL_LO, BAL_HI);
        balG = Math.pow(10.0, balanceDb / 20.0);
    }

    public double balanceDb() { return balanceDb; }

    public double pressure() { return pressure; }
    public double tension() { return tension; }
    public double massRatio() { return massRatio; }
    public double stiffRatio() { return stiffRatio; }
    public double coupling() { return coupling; }
    public double damp1() { return damp1; }
    public double damp2() { return damp2; }
    public double asymmetry() { return asymmetry; }
    public double leak() { return leak; }

    public void reset() {
        phase = 0.0;
        flowPrev = 0.0;
        hp1 = 0.0; hpIn = 0.0;
        balLp = 0.0;
        aspirationLp = 0.0;
        noise.reset(SEED);
    }

    /**
     * Glottal area for one phase position, in [0, 1].
     *
     * <p>The folds open, stay open, then close faster than they opened (that asymmetry is what
     * produces the -12 dB/octave glottal source). {@code tension} narrows the open phase, the
     * {@code coupling}/{@code massRatio} pair skews it, {@code stiffRatio} sharpens the closing
     * edge and {@code asymmetry} makes the two folds part at slightly different times.</p>
     */
    private double areaAnalytic(double ph) {
        double oq = openQuotient();
        // the closed phase never fully seals: a pressed voice keeps a small opening
        double rest = 0.02 + 0.05 * massRatio;
        if (ph >= oq) {
            return rest;                                  // closed: folds in contact
        }
        double t = ph / oq;                               // 0..1 across the open phase
        // opening is slow, closing is fast: the peak sits past the middle of the open phase
        double peak = 0.58 + 0.10 * (massRatio - 0.16) / 0.29 - 0.06 * asymmetry;
        if (peak < 0.4) peak = 0.4;
        if (peak > 0.8) peak = 0.8;
        double a;
        if (t <= peak) {
            double u = t / peak;
            a = Math.pow(Math.sin(0.5 * Math.PI * u), 1.0 + 0.9 * damp1);
        } else {
            double u = (t - peak) / (1.0 - peak);
            a = Math.pow(Math.cos(0.5 * Math.PI * u), 1.0 + 1.6 * stiffRatio * 0.5 + 1.2 * damp2);
        }
        return rest + (1.0 - rest) * a;
    }

    private void ensureWaveTables() {
        if (areaTableDirty) {
            for (int i = 0; i <= AREA_TABLE_SIZE; i++)
                areaTable[i] = areaAnalytic(i / (double) AREA_TABLE_SIZE);
            areaTableDirty = false;
        }
        if (flowTableDirty) {
            for (int i = 0; i <= FLOW_TABLE_SIZE; i++) {
                double open = i / (double) FLOW_TABLE_SIZE;
                flowTable[i] = pressureRoot * open * Math.sqrt(Math.max(0.0, 1.0 - open));
            }
            flowTableDirty = false;
        }
    }

    private double area(double ph) {
        ensureWaveTables();
        double x = ph * AREA_TABLE_SIZE;
        int i = (int) x;
        if (i < 0 || i >= AREA_TABLE_SIZE) return areaAnalytic(wrap(ph));
        double f = x - i;
        return areaTable[i] + (areaTable[i + 1] - areaTable[i]) * f;
    }

    private double glottalFlow(double open) {
        double x = open * FLOW_TABLE_SIZE;
        if (x <= 0.0) return 0.0;
        if (x >= FLOW_TABLE_SIZE) return flowTable[FLOW_TABLE_SIZE];
        int i = (int) x;
        double f = x - i;
        return flowTable[i] + (flowTable[i + 1] - flowTable[i]) * f;
    }

    /**
     * Advances one output sample.
     *
     * @param hz fundamental in Hz (the tension trim is applied on top of it)
     * @return the excitation sample (glottal flow derivative, radiation-shaped)
     */
    public float sample(double hz) {
        if (!(hz > 20.0) || hz > 4000.0) hz = 220.0;
        // Tension changes the fold shape/open quotient, not the requested note pitch.
        // Multiplying F0 here made every trained tension silently detune the singer.
        double dp = hz / sr;

        // Bernoulli: flow through the smallest area. The tract is at atmospheric pressure here, so
        // the flow is sqrt(pressure) times the area, with the pressure cut by the open area (as in
        // the Pink Trombone glottis). Both folds part asymmetrically: the second one starts later
        // and with a smaller area, which is the left/right asymmetry of a real larynx.
        double ag = area(phase);
        double agB = area(wrap(phase - 0.012 * asymmetry));
        double open = 0.5 * (ag + agB);
        double flow = glottalFlow(open);

        // aspiration: turbulence through the partly closed glottis
        if (aspirationScale > 0.0) {
            double rawAsp = noise.next() * ASP_GAIN * pressure * (0.25 + 0.75 * (1.0 - open));
            if (aspirationCutoffHz <= 0.0) aspirationLp = rawAsp;
            else aspirationLp = aspirationPole * aspirationLp + (1.0 - aspirationPole) * rawAsp;
            if (aspirationPost) aspirationPending = aspirationScale * aspirationLp;
            else flow += aspirationScale * aspirationLp;
        }

        phase += dp;
        if (phase >= 1.0) phase -= 1.0;

        // source = d(flow)/dt, plus the constant leak
        double src = (flow - flowPrev) * sr * 0.00012 + flow * leak;
        flowPrev = flow;

        // radiation: one-pole highpass at RAD_HZ (y[n] = a*(y[n-1] + x[n] - x[n-1]))
        double a = radiationPole;
        hp1 = a * (hp1 + src - hpIn);
        hpIn = src;
        if (aspirationPost && aspirationScale > 0.0) {
            hp1 += aspirationPostGain * aspirationPending;
        }

        // spectral balance: one-pole shelf, state always tracks so a change never clicks
        balLp += (1.0 - balP) * (hp1 - balLp);
        double y = (balG == 1.0) ? hp1 : balLp + balG * (hp1 - balLp);

        double out = y * OUT_TRIM;
        if (!(out > -1.0e6 && out < 1.0e6)) {
            reset();
            return 0.0f;
        }
        return (float) out;
    }

    /** current glottal opening 0..1 (used by the probes) */
    public double area() { return area(phase); }

    /** glottal opening 0..1 at an arbitrary cycle phase (live monitor and probes) */
    public double areaAt(double ph) { return area(wrap(ph)); }

    /** open quotient implied by the current parameters: fraction of the cycle the folds part */
    public double openQuotient() {
        // a stiffer fold closes sooner
        return clamp(0.72 - 0.30 * (tension - 0.80) / 0.45
                - 0.10 * (coupling - 0.20) / 1.40, 0.28, 0.85);
    }

    /** true when the oscillator is actually vibrating */
    public boolean oscillating() { return pressure > 0; }

    private static double wrap(double v) {
        while (v < 0) v += 1.0;
        while (v >= 1.0) v -= 1.0;
        return v;
    }

    private static double clamp(double v, double lo, double hi) {
        if (Double.isNaN(v)) return lo;
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }

    private static double clamp(double v, double dflt, double lo, double hi) {
        if (Double.isNaN(v)) return dflt;
        if (v < lo) return lo;
        if (v > hi) return hi;
        return v;
    }
}
