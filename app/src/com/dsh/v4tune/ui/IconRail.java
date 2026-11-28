package com.dsh.v4tune.ui;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.view.MotionEvent;
import android.view.View;

import com.dsh.v4tune.i18n.L;

/**
 * Left icon rail (v12.4 layout): one vertical strip of square icon buttons with a small caption,
 * so the piano roll can use almost the whole width instead of a wide text toolbar.
 *
 * <p>Every icon is drawn from the same 24x24 stroke grid and the same paint, which is what keeps
 * the set looking like one family; adding a button means adding a path here, not a new drawable.</p>
 */
public class IconRail extends View {

    public interface Listener { void onRailItem(int item); }

    public static final int ITEM_NEW = 0, ITEM_OPEN = 1, ITEM_SAVE = 2, ITEM_PLAY = 3,
            ITEM_UNDO = 4, ITEM_REDO = 5, ITEM_TOOLS = 6, ITEM_AI = 7, ITEM_LAYOUT = 8,
            ITEM_MORE = 9;
    private static final int COUNT = 10;

    private final String[] labels = new String[COUNT];
    private final Paint bgP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint iconP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint labelP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint pressP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint logoP = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final RectF r = new RectF();
    private final Path path = new Path();

    private float density;
    private float btn, step, topPad, labelBaseline, iconSz;
    /** labeled mode: the icon sits above the caption, this is its y shift from the slot center */
    private float iconInset;
    private boolean playing;
    /** 挤的时候只画图标不画文字，保证 8 个按钮都落在上半屏 */
    private boolean showLabel = true;
    private int pressed = -1;
    private Listener listener;

    public IconRail(Context c) {
        super(c);
        density = c.getResources().getDisplayMetrics().density;
        labels[ITEM_NEW] = L.t("toolbar.new");
        labels[ITEM_OPEN] = L.t("toolbar.open");
        labels[ITEM_SAVE] = L.t("toolbar.save");
        labels[ITEM_PLAY] = L.t("rail.play");
        labels[ITEM_UNDO] = L.t("toolbar.undo");
        labels[ITEM_REDO] = L.t("toolbar.redo");
        labels[ITEM_TOOLS] = L.t("menu.tools");
        labels[ITEM_AI] = L.t("transport.ai");
        labels[ITEM_LAYOUT] = L.t("rail.layout");
        labels[ITEM_MORE] = L.t("start.more");

        bgP.setColor(Theme.PANEL);
        iconP.setStyle(Paint.Style.STROKE);
        iconP.setStrokeWidth(dp(1.7f));
        iconP.setStrokeCap(Paint.Cap.ROUND);
        iconP.setStrokeJoin(Paint.Join.ROUND);
        iconP.setColor(Theme.TEXT_DIM);
        labelP.setTextSize(dp(9f));
        labelP.setTextAlign(Paint.Align.CENTER);
        labelP.setColor(Theme.TEXT_DIM);
        pressP.setColor(Theme.withAlpha(Theme.ACCENT, 0x33));
        setFocusable(true);
    }

    /** long press: only the workbench-layout button uses it (reset the saved split) */
    public interface LongListener { void onRailItemLong(int item); }

    private LongListener longListener;
    private long downAt;
    /** the layout button stays lit while the workbench adjust mode is on */
    private boolean layoutMode;

    public void setListener(Listener l) { listener = l; }

    public void setLongListener(LongListener l) { longListener = l; }

    public void setLayoutMode(boolean on) {
        if (layoutMode == on) return;
        layoutMode = on;
        invalidate();
    }

    /** which item sits under this local y, or -1 (used to keep only the layout button live in adjust mode) */
    public int itemAtY(float y) { return hitItem(y); }

    public void setPlaying(boolean p) {
        if (playing == p) return;
        playing = p;
        labels[ITEM_PLAY] = L.t(p ? "rail.stop" : "rail.play");
        invalidate();
    }

    private float dp(float v) { return v * density; }

    @Override
    protected void onMeasure(int wSpec, int hSpec) {
        int w = resolveSize((int) dp(64f), wSpec);
        int h = resolveSize((int) dp(56f) * COUNT + (int) dp(64f), hSpec);
        setMeasuredDimension(w, h);
    }

    /** the launcher icon, drawn once at rail size; null means "no icon, fall back to the letter" */
    private android.graphics.Bitmap logoTex;
    private boolean logoTried;

    private android.graphics.Bitmap logoBitmap() {
        if (logoTried) return logoTex;
        logoTried = true;
        try {
            String pkg = getContext().getPackageName();
            int id = getResources().getIdentifier("ic_launcher", "mipmap", pkg);
            if (id == 0) id = getResources().getIdentifier("ic_launcher_round", "mipmap", pkg);
            if (id == 0) return null;
            android.graphics.drawable.Drawable d = getResources().getDrawable(id);
            int sz = Math.max(8, Math.round(dp(26f) * 2f));
            android.graphics.Bitmap b = android.graphics.Bitmap.createBitmap(sz, sz,
                    android.graphics.Bitmap.Config.ARGB_8888);
            android.graphics.Canvas bc = new android.graphics.Canvas(b);
            d.setBounds(0, 0, sz, sz);
            d.draw(bc);
            logoTex = b;
        } catch (Throwable ignored) {
        }
        return logoTex;
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);
        // v3（用户要求）：整条导轨的按钮只能占**上半屏**，下半屏至少留 1/2 空白。
        // v4：按钮从 8 个变成 10 个（工具 + 工作台调节），可用高度取 50% 才不把图标压成一条线，
        // 空白仍是 50%（判据是日志里 bottom 不超过 h*0.5）。
        // 之前是按整条高度均分（step = avail / COUNT），横屏手机上按钮会一路排到底，
        // 看起来像「左边一列塞满」。现在把可用高度硬压到 h * 0.5，按钮和字号跟着缩，
        // 挤到放不下文字时就退化成纯图标（图标本身再放大一点，保证还能点）。
        float contentMax = h * 0.50f;                      // 上半屏封顶；10 个按钮也只占到这里
        topPad = Math.min(dp(40f), Math.max(dp(10f), h * 0.06f));
        if (topPad > contentMax * 0.32f) topPad = contentMax * 0.32f;
        float avail = Math.max(0f, contentMax - topPad - dp(2f));

        // v5（用户要求）：进入软件时先量一遍「加上文字标签会不会超出屏幕」——
        // 不再用 step/btn 的经验阈值。带字时每个按钮至少要：图标 + 间距 + 文字高 + 上下留白，
        // 再换算成 10 个槽位总共要占的高度，与这一屏真正可用的高度（上半屏封顶）比。
        labelP.setTextSize(dp(9f));
        Paint.FontMetrics fm = labelP.getFontMetrics();
        float textH = fm.descent - fm.ascent;
        float iconFull = dp(19f);
        float btnNeedLabel = iconFull + dp(2.5f) + textH + dp(4f);
        float stepNeedLabel = btnNeedLabel + dp(2f);       // btn <= step - 2
        float needTotal = topPad + stepNeedLabel * COUNT;

        // 横向同样要量：最长的一条标签必须落在轨道宽度里，才算「放得下」
        float maxLabelW = 0f;
        for (int i = 0; i < COUNT; i++) maxLabelW = Math.max(maxLabelW, labelP.measureText(labels[i]));
        boolean widthOk = maxLabelW <= w - dp(4f);

        showLabel = needTotal <= contentMax && widthOk && stepNeedLabel <= dp(58f);
        if (showLabel) {
            step = Math.min(dp(58f), Math.max(stepNeedLabel, avail / COUNT));
        } else {
            step = Math.min(dp(58f), avail / COUNT);
        }
        if (step < dp(10f)) step = dp(10f);                // 不让按钮缩成一条线
        if (topPad + step * COUNT > contentMax) {          // 下限把内容顶出上半屏时反算
            step = Math.max(dp(7f), (contentMax - topPad) / COUNT);
        }
        btn = Math.min(Math.min(dp(46f), w - dp(8f)), step - dp(2f));
        if (btn < dp(8f)) btn = dp(8f);
        // 上面是理想值；真正分到按钮后还要再确认一次，装不下就退回纯图标
        boolean labelFits = showLabel && btn >= iconFull + dp(2.5f) + textH + dp(2f);
        showLabel = labelFits;
        iconSz = Math.min(dp(19f), btn * (showLabel ? 0.62f : 0.80f));
        labelP.setTextSize(Math.min(dp(9f), btn * 0.26f));
        if (showLabel) {
            // 图标在上、文字在下，整块在按钮里居中（旧画法是图标居中、文字压在按钮下沿，小按钮会叠字）
            float block = iconSz + dp(2.5f) + textH;
            iconInset = iconSz * 0.5f - block * 0.5f;
            labelBaseline = (-block * 0.5f + iconSz + dp(2.5f)) - fm.ascent;
        } else {
            iconInset = 0f;
            labelBaseline = btn * 0.5f - dp(2f);
        }
        android.util.Log.i("BriVoice", "rail v5: h=" + h + " w=" + w + " half=" + (int) contentMax
                + " top=" + (int) topPad + " avail=" + (int) avail
                + " need=" + (int) stepNeedLabel + "*" + COUNT + "=" + (int) needTotal
                + " textH=" + (int) (textH * 10) / 10f + " maxW=" + (int) maxLabelW
                + " widthOk=" + widthOk + " -> step=" + (int) step + " btn=" + (int) btn
                + " bottom=" + (int) (topPad + step * COUNT) + " label=" + showLabel);
    }

    @Override
    protected void onDraw(Canvas c) {
        int w = getWidth();
        c.drawColor(Theme.BG_DEEP);
        c.drawRect(dp(1f), 0f, w - dp(1f), getHeight(), bgP);

        // logo mark: the launcher icon itself, falling back to the initial if it cannot be loaded
        android.graphics.Bitmap mark = logoBitmap();
        float logosz = Math.min(dp(26f), Math.max(dp(14f), topPad * 0.55f));
        float logocy = topPad * 0.5f;
        if (mark != null) {
            r.set(w * 0.5f - logosz * 0.5f, logocy - logosz * 0.5f,
                    w * 0.5f + logosz * 0.5f, logocy + logosz * 0.5f);
            c.drawBitmap(mark, null, r, logoP);
        } else {
            logoP.setColor(Theme.ACCENT);
            logoP.setTextSize(Math.min(dp(19f), logosz));
            logoP.setTextAlign(Paint.Align.CENTER);
            logoP.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            c.drawText("B", w * 0.5f, logocy + logosz * 0.3f, logoP);
        }

        float cx = w * 0.5f;
        for (int i = 0; i < COUNT; i++) {
            float cy = topPad + step * i + step * 0.5f;
            r.set(cx - btn * 0.5f, cy - btn * 0.5f, cx + btn * 0.5f, cy + btn * 0.5f);
            boolean on = (i == ITEM_PLAY && playing) || (i == ITEM_LAYOUT && layoutMode);
            if (on) {
                bgP.setColor(Theme.ACCENT);
                c.drawRoundRect(r, dp(12f), dp(12f), bgP);
                bgP.setColor(Theme.PANEL);
            } else if (i == pressed) {
                c.drawRoundRect(r, dp(12f), dp(12f), pressP);
            }
            iconP.setColor(on ? Theme.ON_PRIMARY : Theme.TEXT);
            drawIcon(c, i, cx, cy + iconInset, on);
            if (showLabel) {
                labelP.setColor(on ? Theme.ACCENT : Theme.TEXT_DIM);
                c.drawText(labels[i], cx, cy + labelBaseline, labelP);
            }
        }
    }

    private void drawIcon(Canvas c, int item, float cx, float cy, boolean on) {
        float s = iconSz / 24f;               // icon box scales with the button, drawn on a 24 unit grid
        c.save();
        c.translate(cx - iconSz * 0.5f, cy - iconSz * 0.5f);
        c.scale(s, s);
        path.reset();
        switch (item) {
            case ITEM_NEW:
                c.drawLine(12, 5, 12, 19, iconP);
                c.drawLine(5, 12, 19, 12, iconP);
                break;
            case ITEM_OPEN:
                path.moveTo(3, 8); path.lineTo(10, 8); path.lineTo(12, 11); path.lineTo(21, 11);
                path.lineTo(21, 19); path.lineTo(3, 19); path.close();
                c.drawPath(path, iconP);
                break;
            case ITEM_SAVE:
                c.drawRect(4, 4, 20, 20, iconP);
                c.drawRect(8, 4, 16, 10, iconP);
                c.drawRect(7, 14, 17, 20, iconP);
                break;
            case ITEM_PLAY:
                if (on) { c.drawRect(7, 7, 17, 17, iconP); }
                else {
                    path.moveTo(7, 5); path.lineTo(19, 12); path.lineTo(7, 19); path.close();
                    c.drawPath(path, iconP);
                }
                break;
            case ITEM_UNDO:
                path.moveTo(8, 7); path.lineTo(4, 11); path.lineTo(8, 15);
                c.drawPath(path, iconP);
                path.reset();
                path.moveTo(4, 11); path.lineTo(14, 11);
                path.quadTo(20, 11, 20, 16);
                c.drawPath(path, iconP);
                break;
            case ITEM_REDO:
                path.moveTo(16, 7); path.lineTo(20, 11); path.lineTo(16, 15);
                c.drawPath(path, iconP);
                path.reset();
                path.moveTo(20, 11); path.lineTo(10, 11);
                path.quadTo(4, 11, 4, 16);
                c.drawPath(path, iconP);
                break;
            case ITEM_TOOLS: {
                // sliders: two rails, one knob each
                c.drawLine(3, 8, 21, 8, iconP);
                c.drawCircle(8, 8, 2.4f, iconP);
                c.drawLine(3, 16, 21, 16, iconP);
                c.drawCircle(16, 16, 2.4f, iconP);
                break;
            }
            case ITEM_LAYOUT: {
                // a window split into panes: the drag handles of the adjust mode
                c.drawRect(3, 4, 21, 20, iconP);
                c.drawLine(3, 11, 21, 11, iconP);
                c.drawLine(12, 11, 12, 20, iconP);
                break;
            }
            case ITEM_AI:
                path.moveTo(12, 3); path.lineTo(14, 9.5f); path.lineTo(20.5f, 12);
                path.lineTo(14, 14.5f); path.lineTo(12, 21); path.lineTo(10, 14.5f);
                path.lineTo(3.5f, 12); path.lineTo(10, 9.5f); path.close();
                c.drawPath(path, iconP);
                break;
            default:                          // more
                c.drawCircle(6, 12, 1.7f, iconP);
                c.drawCircle(12, 12, 1.7f, iconP);
                c.drawCircle(18, 12, 1.7f, iconP);
                break;
        }
        c.restore();
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        float x = e.getX(), y = e.getY();
        int hit = hitItem(y);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                pressed = hit;
                downAt = android.os.SystemClock.uptimeMillis();
                invalidate();
                return true;
            case MotionEvent.ACTION_MOVE:
                if (hit != pressed) { pressed = hit; invalidate(); }
                return true;
            case MotionEvent.ACTION_UP:
                int p = pressed;
                pressed = -1;
                invalidate();
                if (p >= 0 && p == hit) {
                    performClick();
                    boolean longPress = p == ITEM_LAYOUT
                            && android.os.SystemClock.uptimeMillis() - downAt >= 520L;
                    if (longPress && longListener != null) longListener.onRailItemLong(p);
                    else if (listener != null) listener.onRailItem(p);
                }
                return true;
            case MotionEvent.ACTION_CANCEL:
                pressed = -1;
                invalidate();
                return true;
        }
        return super.onTouchEvent(e);
    }

    private int hitItem(float y) {
        if (step <= 0f) return -1;
        int i = (int) ((y - topPad) / step);
        if (i < 0 || i >= COUNT) return -1;
        float cy = topPad + step * i + step * 0.5f;
        // 10 个按钮排下来每个槽只有 ~12dp，按槽而不是按方块判定命中，手指才点得准
        if (Math.abs(y - cy) > Math.max(btn * 0.5f, step * 0.5f)) return -1;
        return i;
    }

    @Override
    public boolean performClick() { return super.performClick(); }
}