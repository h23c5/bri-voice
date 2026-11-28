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
    /** 用户样式（调节 → 工具栏设置）：图标 dp、文字标签模式、槽位顺序 */
    private float iconUserDp = 19f;
    /** 0 = 自动（按实测决定），1 = 强制显示，2 = 强制隐藏 */
    private int labelMode = 0;
    private int[] order = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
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
        readStylePrefs();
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

    private android.content.SharedPreferences prefs() {
        return getContext().getSharedPreferences("brivoice", Context.MODE_PRIVATE);
    }

    /** 读取保存的工具栏样式；顺序串坏掉就退回内置顺序 */
    private void readStylePrefs() {
        android.content.SharedPreferences sp = prefs();
        iconUserDp = Math.max(8f, Math.min(24f, sp.getFloat("railIconDp", 19f)));
        labelMode = sp.getInt("railLabelMode", 0);
        if (labelMode < 0 || labelMode > 2) labelMode = 0;
        int[] def = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9};
        String raw = sp.getString("railOrder", null);
        int[] o = def.clone();
        boolean ok = raw != null;
        if (ok) {
            String[] parts = raw.split(",");
            ok = parts.length == COUNT;
            boolean[] seen = new boolean[COUNT];
            for (int i = 0; ok && i < COUNT; i++) {
                try {
                    int v = Integer.parseInt(parts[i].trim());
                    if (v < 0 || v >= COUNT || seen[v]) ok = false;
                    else { seen[v] = true; o[i] = v; }
                } catch (NumberFormatException e) { ok = false; }
            }
        }
        order = ok ? o : def;
    }

    public float iconDp() { return iconUserDp; }

    public int labelMode() { return labelMode; }

    public int[] order() { return order.clone(); }

    public String labelOf(int item) { return labels[item]; }

    public void setIconDp(float v) {
        iconUserDp = Math.max(8f, Math.min(24f, v));
        prefs().edit().putFloat("railIconDp", iconUserDp).apply();
        relayoutNow();
    }

    public void setLabelMode(int mode) {
        labelMode = Math.max(0, Math.min(2, mode));
        prefs().edit().putInt("railLabelMode", labelMode).apply();
        relayoutNow();
    }

    public void setOrder(int[] o) {
        if (o == null || o.length != COUNT) return;
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < COUNT; i++) { if (i > 0) sb.append(','); sb.append(o[i]); }
        prefs().edit().putString("railOrder", sb.toString()).apply();
        readStylePrefs();
        relayoutNow();
    }

    /** 交换相邻两槽（dir=-1 上移、1 下移）并保存，命中判定跟着 order 自动变 */
    public void moveSlot(int slot, int dir) {
        int to = slot + dir;
        if (slot < 0 || slot >= COUNT || to < 0 || to >= COUNT) return;
        int[] o = order.clone();
        int tmp = o[slot]; o[slot] = o[to]; o[to] = tmp;
        setOrder(o);
    }

    /** 只改了偏好不会触发重新测量，这里按当前尺寸再算一遍 */
    private void relayoutNow() {
        if (getWidth() > 0 && getHeight() > 0) relayout(getWidth(), getHeight());
        invalidate();
        android.util.Log.i("BriVoice", "rail style: icon=" + iconUserDp + " labelMode=" + labelMode
                + " order=" + java.util.Arrays.toString(order) + " showLabel=" + showLabel);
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
        relayout(w, h);
    }

    /** 标签/图标/顺序的决策集中在这里：改了设置能原地重算（onSizeChanged 不会重跑） */
    private void relayout(int w, int h) {
        // v3（用户要求）：整条导轨的按钮只能占**上半屏**，下半屏至少留 1/2 空白。
        // v4：按钮从 8 个变成 10 个（工具 + 工作台调节），可用高度取 50% 才不把图标压成一条线，
        // 空白仍是 50%（判据是日志里 bottom 不超过 h*0.5）。
        // 之前是按整条高度均分（step = avail / COUNT），横屏手机上按钮会一路排到底，
        // 看起来像「左边一列塞满」。现在把可用高度硬压到 h * 0.5，按钮和字号跟着缩，
        // 挤到放不下文字时就退化成纯图标（图标本身再放大一点，保证还能点）。
        // v6（用户反馈「文本标签没加上」）：判据回到原话——「加上文字标签会不会超出屏幕」，
        // 比的是**窗口可用高度**，不是上半屏封顶。旧写法拿 need 跟 h*0.50 比，
        // 10 槽 ×38dp ≈ 380dp 在手机横竖屏都必然大于半屏，于是标签永远判「放不下」，
        // 用户一次都没见过标签。现在分两档量：A 档 19dp 图标（宽松），放不下再试
        // B 档 14dp 图标 + 8dp 字号（紧凑），两档都不行才退回纯图标；
        // 纯图标时仍守「下半屏留 1/2 空白」的老规矩。
        float contentMax = h * 0.50f;                      // 纯图标模式的上半屏封顶
        float winAvail = Math.max(0f, h - dp(4f));         // 屏幕可用高度（含底部安全边）
        topPad = Math.min(dp(40f), Math.max(dp(10f), h * 0.06f));

        labelP.setTextSize(dp(9f));
        Paint.FontMetrics fmA = labelP.getFontMetrics();
        float textHA = fmA.descent - fmA.ascent;
        labelP.setTextSize(dp(8f));
        Paint.FontMetrics fmB = labelP.getFontMetrics();
        float textHB = fmB.descent - fmB.ascent;
        Paint.FontMetrics fm = fmA;
        float textH = textHA;

        float needA = topPad + (dp(19f) + dp(2.5f) + textHA + dp(4f) + dp(2f)) * COUNT;
        float needB = topPad + (dp(14f) + dp(1f) + textHB + dp(1.5f) + dp(1f)) * COUNT;
        int tier = needA <= winAvail ? 0 : (needB <= winAvail ? 1 : -1);
        float iconFull = dp(19f);
        float gapIco = dp(2.5f);
        float padIn = dp(4f);
        float stepGap = dp(2f);
        if (tier == 1) {
            iconFull = dp(14f);
            gapIco = dp(1f);
            padIn = dp(1.5f);
            stepGap = dp(1f);
            textH = textHB;
            fm = fmB;
        }
        float btnNeedLabel = iconFull + gapIco + textH + padIn;
        float stepNeedLabel = btnNeedLabel + stepGap;

        // 横向同样要量：最长的一条标签必须落在轨道宽度里，才算「放得下」
        float maxLabelW = 0f;
        for (int i = 0; i < COUNT; i++) maxLabelW = Math.max(maxLabelW, labelP.measureText(labels[i]));
        boolean widthOk = maxLabelW <= w - dp(4f);

        // 用户的「文字标签」开关优先于自动判定（调节 → 工具栏设置）
        if (labelMode == 2) {                      // 强制隐藏
            showLabel = false;
        } else if (labelMode == 1) {               // 强制显示：紧凑档也放不下就照画
            if (tier < 0) tier = 1;
            showLabel = true;
        } else {                                   // 自动：实测放得下才显示
            showLabel = tier >= 0 && widthOk && stepNeedLabel <= dp(58f);
        }
        // 能守住「下半屏留白」就守（标签也放得进半屏），守不住才用整屏高度；
        // 纯图标模式仍然一律封顶在 half。
        boolean keepHalf = topPad + stepNeedLabel * COUNT <= contentMax;
        // 纯图标模式默认仍守「下半屏留白」；但用户把图标调大时，半屏放不下就用整窗高度，
        // 否则「关掉文字 / 调大图标」反而把图标压小（v4 用户可调）。
        float stepIconNeed = dp(iconUserDp) / 0.90f + dp(2.5f);
        boolean iconNeedsFull = topPad + stepIconNeed * COUNT > contentMax;
        float maxBottom = showLabel ? (keepHalf ? contentMax : winAvail)
                : (iconNeedsFull && topPad + stepIconNeed * COUNT <= winAvail ? winAvail : contentMax);
        float avail = Math.max(0f, maxBottom - topPad - dp(2f));
        if (showLabel) {
            step = Math.min(dp(58f), Math.max(stepNeedLabel, avail / COUNT));
        } else {
            step = Math.min(dp(58f), avail / COUNT);
        }
        if (step < dp(10f)) step = dp(10f);                // 不让按钮缩成一条线
        if (topPad + step * COUNT > maxBottom) {           // 下限把内容顶出可用高度时反算
            step = Math.max(dp(7f), (maxBottom - topPad) / COUNT);
        }
        btn = Math.min(Math.min(dp(46f), w - dp(8f)), step - dp(2f));
        if (btn < dp(8f)) btn = dp(8f);
        // 上面是理想值；真正分到按钮后还要再确认一次，装不下就退回纯图标
        boolean labelFits = showLabel && btn >= iconFull + gapIco + textH + dp(2f);
        showLabel = labelFits;
        // 图标明显大过「带标签时能给的大小」：自动模式先把文字让出来，图标才能真的变大。
        // 阈值贴着标签档的上限（btn*0.62），默认 19dp 仍带标签，20dp 起才让位。
        if (showLabel && labelMode == 0 && dp(iconUserDp) > btn * 0.62f + dp(1.5f)) {
            showLabel = false;
        }
        iconSz = Math.min(dp(iconUserDp), btn * (showLabel ? 0.62f : 0.90f));
        if (showLabel) {                               // 强制显示时图标不得挤掉文字
            iconSz = Math.min(iconSz, Math.max(dp(9f), btn - dp(1f) - gapIco - textH));
        }
        labelP.setTextSize(Math.min(tier == 1 ? dp(8f) : dp(9f), btn * 0.26f));
        if (showLabel) {
            // 图标在上、文字在下，整块在按钮里居中（旧画法是图标居中、文字压在按钮下沿，小按钮会叠字）
            float block = iconSz + gapIco + textH;
            iconInset = iconSz * 0.5f - block * 0.5f;
            labelBaseline = (-block * 0.5f + iconSz + gapIco) - fm.ascent;
        } else {
            iconInset = 0f;
            labelBaseline = btn * 0.5f - dp(2f);
        }
        android.util.Log.i("BriVoice", "rail v7: h=" + h + " w=" + w + " half=" + (int) contentMax
                + " icon=" + iconUserDp + " mode=" + labelMode
                + " win=" + (int) winAvail + " top=" + (int) topPad
                + " needA=" + (int) needA + " needB=" + (int) needB + " tier=" + tier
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
            int item = order[i];               // 槽位顺序来自设置，图标/标签/命中都跟着 item 走
            float cy = topPad + step * i + step * 0.5f;
            r.set(cx - btn * 0.5f, cy - btn * 0.5f, cx + btn * 0.5f, cy + btn * 0.5f);
            boolean on = (item == ITEM_PLAY && playing) || (item == ITEM_LAYOUT && layoutMode);
            if (on) {
                bgP.setColor(Theme.ACCENT);
                c.drawRoundRect(r, dp(12f), dp(12f), bgP);
                bgP.setColor(Theme.PANEL);
            } else if (item == pressed) {
                c.drawRoundRect(r, dp(12f), dp(12f), pressP);
            }
            iconP.setColor(on ? Theme.ON_PRIMARY : Theme.TEXT);
            drawIcon(c, item, cx, cy + iconInset, on);
            if (showLabel) {
                labelP.setColor(on ? Theme.ON_PRIMARY : Theme.TEXT_DIM);
                c.drawText(labels[item], cx, cy + labelBaseline, labelP);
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
        return order[i];
    }

    @Override
    public boolean performClick() { return super.performClick(); }
}