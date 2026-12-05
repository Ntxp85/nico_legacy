package com.xp.nicoics;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Handler;
import android.util.AttributeSet;
import android.view.View;

import java.util.ArrayList;
import java.util.Iterator;

/**
 * Transparent overlay that draws niconico-style danmaku over the video.
 * Scroll comments cross the screen in 4s (fixed duration, like the original),
 * ue/shita comments stay centered for 3s. Playback position comes from the
 * hosting activity's VideoView, so pausing/seeking keeps comments in sync.
 * All APIs used here exist since Android 1.0.
 */
public class DanmakuView extends View {

    public interface PositionProvider {
        int positionMs();
    }

    private static final int SCROLL_MS = 4000;
    private static final int FIXED_MS = 3000;
    private static final int TICK_MS = 40;
    /** Light-decode mode: the CPU is already saturated by software
     *  decoding, so the overlay eases off — a slower redraw tick and
     *  a cap on simultaneously visible comments (extra comments are
     *  skipped at spawn, like the original player under heavy load). */
    private static final int TICK_MS_LIGHT = 60;
    private static final int MAX_ACTIVE_LIGHT = 40;
    private boolean lightMode = false;

    public void setLightMode(boolean on) {
        lightMode = on;
    }

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Handler handler = new Handler();
    private final ArrayList<Active> active = new ArrayList<Active>();
    private ArrayList<Danmaku.Comment> comments;
    private PositionProvider provider;
    private boolean running = false;
    private int nextIdx = 0;
    private int lastPos = -1;
    private int lastVh = 0;
    private float baseSize = 24f;
    private int lanes = 0;

    private static class Active {
        Danmaku.Comment c;
        int lane;
        float w;      // widest line, measured with the drawing typeface
        float size;
        int lines;    // number of text lines (lane occupancy height)
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            step();
            invalidate();
            handler.postDelayed(this, lightMode ? TICK_MS_LIGHT : TICK_MS);
        }
    };

    public DanmakuView(Context ctx) {
        super(ctx);
        init();
    }

    public DanmakuView(Context ctx, AttributeSet attrs) {
        super(ctx, attrs);
        init();
    }

    private void init() {
        setClickable(false); // touches must reach the VideoView underneath
        paint.setShadowLayer(3f, 1.5f, 1.5f, 0xFF000000);
    }

    public void setProvider(PositionProvider p) {
        provider = p;
    }

    /** Geometry rule (the user's spec, settled after the 0.5.15
     *  picture-confined variant was rejected): danmaku always covers
     *  THIS view's own display area — in both players the overlay is
     *  laid out full-screen, so that is the whole screen, letterbox
     *  bars included. Scroll comments enter from the screen's right
     *  edge and leave past its left edge; lanes and text size follow
     *  the full screen height; ue/shita centre on the full screen
     *  width. The geometry must never be derived from the video
     *  view's bounds or the picture rect: the stock VideoView
     *  measures itself down to the picture size (its onMeasure
     *  preserves the video aspect), and any video pane whose bounds
     *  shrink to the picture would otherwise drag the danmaku area
     *  with it — comments then spawn at the picture edge and flow
     *  only over the picture, which is exactly the failure the user
     *  reported on the IS03. Own bounds, in own canvas coordinates,
     *  cannot collapse that way. */
    private int vx() {
        return 0;
    }
    private int vy() {
        return 0;
    }
    private int vw() {
        return getWidth();
    }
    private int vh() {
        return getHeight();
    }

    private void updateMetrics() {
        int h = vh();
        if (h > 0 && h != lastVh) {
            lastVh = h;
            baseSize = Math.max(14f, Math.min(42f, h / 13f));
            lanes = (int) Math.max(1, h / laneH());
        }
    }

    public boolean hasComments() {
        return comments != null;
    }

    public void setComments(ArrayList<Danmaku.Comment> list) {
        comments = list;
        active.clear();
        nextIdx = 0;
        int p = pos();
        while (comments != null && nextIdx < comments.size()
                && comments.get(nextIdx).vposMs < p - 200) {
            nextIdx++;
        }
        lastPos = p;
    }

    public void start() {
        if (!running) {
            running = true;
            handler.post(tick);
        }
    }

    public void stop() {
        running = false;
        handler.removeCallbacks(tick);
    }

    private int pos() {
        if (provider == null) return 0;
        try {
            return provider.positionMs();
        } catch (Exception e) {
            return 0;
        }
    }

    private float laneH() {
        return baseSize * 1.35f;
    }

    private void step() {
        updateMetrics();
        if (comments == null || vw() == 0 || lanes <= 0) return;
        int p = pos();
        if (lastPos >= 0 && (p < lastPos - 1200 || p > lastPos + 5000)) {
            // seeked: drop on-screen comments and re-sync the spawn pointer
            active.clear();
            nextIdx = 0;
            while (nextIdx < comments.size() && comments.get(nextIdx).vposMs < p - 200) nextIdx++;
        }
        lastPos = p;
        while (nextIdx < comments.size() && comments.get(nextIdx).vposMs <= p) {
            spawn(comments.get(nextIdx));
            nextIdx++;
        }
        Iterator<Active> it = active.iterator();
        while (it.hasNext()) {
            Active a = it.next();
            int life = (a.c.pos == 0) ? SCROLL_MS : FIXED_MS;
            if (p - a.c.vposMs > life || p < a.c.vposMs) it.remove();
        }
    }

    /** Per-comment line height (its own text size, unlike the
     *  lane grid which follows baseSize). */
    private float lineH(Active a) {
        return a.size * 1.35f;
    }

    private void spawn(Danmaku.Comment c) {
        if (lightMode && active.size() >= MAX_ACTIVE_LIGHT) return;
        String[] lines = (c.lines != null && c.lines.length > 0)
                ? c.lines : new String[]{c.body};
        int n = lines.length;
        float size = baseSize * c.scale;
        // Multi-line art taller than the whole lane grid would never
        // find a free lane and be dropped entirely; shrink it to fit
        // the grid instead (the original player does the same kind
        // of thing via its small-size commands).
        if (n > 1 && lanes > 0 && n > lanes) {
            size = Math.max(8f, size * lanes / n);
        }
        // Art is measured and drawn monospaced so its columns line
        // up; normal comments keep the default (proportional) face.
        paint.setTypeface(c.art ? Typeface.MONOSPACE : Typeface.DEFAULT);
        paint.setTextSize(size);
        float w = 0;
        for (String ln : lines) {
            float lw = paint.measureText(ln);
            if (lw > w) w = lw;
        }
        Active a = new Active();
        a.c = c;
        a.size = size;
        a.w = w;
        a.lines = n;
        if (c.pos == 0) {
            for (int lane = 0; lane + n <= lanes; lane++) {
                if (scrollLaneFree(lane, n)) { a.lane = lane; active.add(a); return; }
            }
            // no free lane: dropped, like the original player under heavy load
        } else {
            for (int lane = 0; lane + n <= lanes; lane++) {
                if (fixedLaneFree(lane, n, c.pos)) { a.lane = lane; active.add(a); return; }
            }
        }
    }

    /** Lane range [lane, lane+n) overlap test. */
    private static boolean rangesOverlap(int l1, int n1, int l2, int n2) {
        return l1 < l2 + n2 && l2 < l1 + n1;
    }

    private boolean scrollLaneFree(int lane, int n) {
        int p = pos();
        for (Active o : active) {
            if (o.c.pos == 0 && rangesOverlap(lane, n, o.lane, o.lines)) {
                if (scrollX(o, p) + o.w > vx() + vw() - 30) return false;
            }
        }
        return true;
    }

    private boolean fixedLaneFree(int lane, int n, int posKind) {
        for (Active o : active) {
            if (o.c.pos == posKind && rangesOverlap(lane, n, o.lane, o.lines)) return false;
        }
        return true;
    }

    private float scrollX(Active a, int nowPos) {
        float t = (nowPos - a.c.vposMs) / (float) SCROLL_MS;
        return vx() + vw() - t * (vw() + a.w);
    }

    @Override
    protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        if (comments == null) return;
        updateMetrics();
        int p = pos();
        int x0 = vx();
        int y0 = vy();
        int W = vw();
        int H = vh();
        canvas.save();
        canvas.clipRect(x0, y0, x0 + W, y0 + H);
        for (Active a : active) {
            paint.setTypeface(a.c.art ? Typeface.MONOSPACE : Typeface.DEFAULT);
            paint.setTextSize(a.size);
            paint.setColor(a.c.color);
            String[] lines = (a.c.lines != null && a.c.lines.length > 0)
                    ? a.c.lines : new String[]{a.c.body};
            float lh = lineH(a);
            float x;
            float yTop; // baseline of the first (top) line
            if (a.c.pos == 0) {
                x = scrollX(a, p);
                yTop = y0 + a.lane * laneH() + baseSize * 1.1f;
                for (int j = 0; j < lines.length; j++) {
                    canvas.drawText(lines[j], x, yTop + j * lh, paint);
                }
            } else if (a.c.pos == 1) {
                x = x0 + (W - a.w) / 2f;
                yTop = y0 + a.lane * laneH() + baseSize * 1.1f;
                for (int j = 0; j < lines.length; j++) {
                    // Art lines keep their own left edge (columns!);
                    // normal multi-line comments stay centered per line.
                    float lx = a.c.art ? x : x0 + (W - paint.measureText(lines[j])) / 2f;
                    canvas.drawText(lines[j], lx, yTop + j * lh, paint);
                }
            } else {
                x = x0 + (W - a.w) / 2f;
                // shita: the block grows upward from the bottom lane;
                // the last line sits on the anchor baseline.
                float yLast = y0 + H - a.lane * laneH() - baseSize * 0.25f;
                for (int j = 0; j < lines.length; j++) {
                    float lx = a.c.art ? x : x0 + (W - paint.measureText(lines[j])) / 2f;
                    canvas.drawText(lines[j], lx,
                            yLast - (lines.length - 1 - j) * lh, paint);
                }
            }
        }
        paint.setTypeface(Typeface.DEFAULT);
        canvas.restore();
    }
}
