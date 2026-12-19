package com.dsh.v4tune.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.View;

import com.dsh.v4tune.synth.StickVoice;
import com.dsh.v4tune.synth.VoiceModel;

/**
 * Live picture of the simulated vocal folds, meant to sit in the lower right corner of the editor.
 *
 * <p>It does not replay the render buffer: it runs its own {@link StickVoice} at display rate with
 * the same learned parameters and the pitch of the note under the playhead. That keeps the picture
 * in step with what is being heard (a song is rendered in bursts, so sampling the render thread
 * would freeze between bursts) and costs one area() evaluation per drawn pixel.</p>
 *
 * <p>The waveform is the glottal opening over 1.5 cycles, sampled from the current phase, so it
 * scrolls as the folds open and close; the dot marks the phase the sound is at right now.</p>
 */
public class FoldMonitorView extends View {

    /** what the monitor needs from the activity; everything is polled once per frame */
    public interface Source {
        /** true while a voice is sounding (song playback or a BriStick audition) */
        boolean foldActive();
        /** MIDI key of the note under the playhead, or -1 on a rest */
        int foldPitchKey();
        /** learned fold parameters of the singer being heard */
        VoiceModel.StickParams foldParams();
        /** false when the singer being heard is not a .v4stick bank (no fold model in the sound) */
        boolean foldTrained();
    }

    private final Paint card = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint border = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint wave = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();
    private final StickVoice fold = new StickVoice();

    private Source source;
    private double phase;
    private long lastMs;
    /** Avoid rebuilding the fold lookup tables on every 60Hz redraw. */
    private long appliedParamsHash = Long.MIN_VALUE;
    private float open;
    private float flow;
    private boolean active;

    public FoldMonitorView(Context c) {
        super(c);
        float d = getResources().getDisplayMetrics().density;
        card.setColor(0xE6151A24);
        border.setStyle(Paint.Style.STROKE);
        border.setStrokeWidth(Math.max(1f, d));
        border.setColor(0x402FBDF0);
        wave.setStyle(Paint.Style.STROKE);
        wave.setStrokeWidth(Math.max(1.4f, 1.6f * d));
        wave.setColor(Theme.ACCENT);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0x332FBDF0);
        text.setColor(Theme.TEXT_DIM);
        text.setTextSize(9.5f * getResources().getDisplayMetrics().scaledDensity);
        dot.setStyle(Paint.Style.FILL);
        dot.setColor(0xFFEAF7FF);
        fold.setSampleRate(1000.0);       // only areaAt() is used; the rate is irrelevant here
    }

    public void setSource(Source s) {
        source = s;
        invalidate();
    }

    @Override
    protected void onDraw(Canvas c) {
        float d = getResources().getDisplayMetrics().density;
        float w = getWidth(), h = getHeight();
        if (w <= 0 || h <= 0) return;

        rect.set(0.5f * d, 0.5f * d, w - 0.5f * d, h - 0.5f * d);
        float r = 10f * d;
        c.drawRoundRect(rect, r, r, card);
        c.drawRoundRect(rect, r, r, border);
        // nothing may bleed outside the card: long status lines would run over the editor
        c.save();
        c.clipRect(rect);

        VoiceModel.StickParams p = (source == null) ? null : source.foldParams();
        if (p == null) p = new VoiceModel.StickParams();
        p.clampAll();
        long paramsHash = 17L;
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.pressure);
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.tension);
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.massRatio);
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.stiffRatio);
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.coupling);
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.damp1);
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.damp2);
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.asymmetry);
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.leak);
        paramsHash = paramsHash * 31 + Double.doubleToLongBits(p.balance);
        if (paramsHash != appliedParamsHash) {
            fold.setPressure(p.pressure);
            fold.setTension(p.tension);
            fold.setMassRatio(p.massRatio);
            fold.setStiffRatio(p.stiffRatio);
            fold.setCoupling(p.coupling);
            fold.setDamping(p.damp1, p.damp2);
            fold.setAsymmetry(p.asymmetry);
            fold.setLeak(p.leak);
            fold.setBalanceDb(p.balance);
            appliedParamsHash = paramsHash;
        }

        boolean play = source != null && source.foldActive();
        boolean trained = source != null && source.foldTrained();
        int key = play ? source.foldPitchKey() : -1;
        boolean sounding = play && trained && key > 0;
        long now = SystemClock.uptimeMillis();
        float dt = (lastMs == 0L) ? 0f : Math.min(0.06f, (now - lastMs) / 1000f);
        lastMs = now;

        double f0 = (key > 0) ? midiHz(key) : 0.0;
        if (sounding && f0 > 0) {
            phase += f0 * dt;
            while (phase >= 1.0) phase -= 1.0;
        }

        // ---- header
        text.setColor(Theme.TEXT_DIM);
        text.setTextAlign(Paint.Align.LEFT);
        c.drawText("声带实时", 9f * d, 15f * d, text);
        text.setTextAlign(Paint.Align.RIGHT);
        if (!trained) {
            c.drawText("未用声带", w - 9f * d, 15f * d, text);
        } else if (sounding) {
            text.setColor(Theme.ACCENT);
            c.drawText(String.format(java.util.Locale.US, "%d Hz", Math.round(f0)), w - 9f * d, 15f * d, text);
        } else {
            c.drawText(play ? "休止" : "未发声", w - 9f * d, 15f * d, text);
        }

        // ---- glottal opening waveform
        float left = 9f * d, right = w - 9f * d;
        float top = 22f * d, bottom = 58f * d;
        float baseY = bottom - 3f * d;
        float amp = bottom - top - 5f * d;
        open = sounding ? (float) fold.areaAt(phase) : 0.06f;
        double press = Math.max(0.0, 1.0 - open);
        flow = sounding ? (float) (Math.sqrt(press) * open / 0.25) : 0f;
        if (flow > 1f) flow = 1f;

        path.reset();
        int steps = Math.max(24, (int) (right - left));
        for (int i = 0; i <= steps; i++) {
            float x = left + (right - left) * i / steps;
            double a = sounding ? fold.areaAt(phase + (i / (double) steps) * 1.5) : 0.06;
            float y = baseY - (float) a * amp;
            if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        // fill under the curve, then the curve itself
        path.lineTo(right, bottom);
        path.lineTo(left, bottom);
        path.close();
        c.drawPath(path, fill);
        path.reset();
        for (int i = 0; i <= steps; i++) {
            float x = left + (right - left) * i / steps;
            double a = sounding ? fold.areaAt(phase + (i / (double) steps) * 1.5) : 0.06;
            float y = baseY - (float) a * amp;
            if (i == 0) path.moveTo(x, y); else path.lineTo(x, y);
        }
        c.drawPath(path, wave);
        if (sounding) {
            c.drawCircle(left + 1f * d, baseY - open * amp, 2.1f * d, dot);
        }

        // ---- one line of numbers: opening / airflow / tension
        text.setColor(Theme.TEXT_DIM);
        text.setTextAlign(Paint.Align.LEFT);
        String line;
        if (!trained) line = "声库未用声带模型";
        else if (sounding) line = String.format(java.util.Locale.US, "开 %d%%  流 %d%%  张 %.2f",
                Math.round(open * 100f), Math.round(flow * 100f), p.tension);
        else line = play ? "休止（无音符）" : "播放或试听时显示";
        c.drawText(line, 9f * d, h - 9f * d, text);
        c.restore();

        // a sounding note animates at display rate; a rest (or silence) only needs a slow poll
        if (sounding) postInvalidateOnAnimation();
        else postInvalidateDelayed(180L);
    }

    @Override
    protected void onVisibilityChanged(View changed, int visibility) {
        super.onVisibilityChanged(changed, visibility);
        lastMs = 0L;
        if (visibility == View.VISIBLE) invalidate();
    }

    @Override
    protected void onAttachedToWindow() {
        super.onAttachedToWindow();
        lastMs = 0L;
        invalidate();
    }

    private static double midiHz(int key) {
        return 440.0 * Math.pow(2.0, (key - 69) / 12.0);
    }
}
