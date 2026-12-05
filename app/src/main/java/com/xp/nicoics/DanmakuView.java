package com.xp.nicoics;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.View;

import java.util.ArrayList;
import java.util.Iterator;

public class DanmakuView extends View {
    public interface PositionProvider {
        int positionMs();
    }

    private static final int SCROLL_MS = 4000;
    private static final int FIXED_MS = 3000;
    private static final int TICK_MS = 40;

    private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Handler handler = new Handler(Looper.getMainLooper());
    private HandlerThread pollThread;
    private Handler pollHandler;
    private final ArrayList<Active> active = new ArrayList<>();
    private ArrayList<Danmaku.Comment> comments;
    private PositionProvider provider;
    private View videoView;
    private boolean running = false;
    private int nextIdx = 0;
    private int lastPos = -1;
    private volatile int lastKnownPos = 0;
    private int lastVh = 0;
    private float baseSize = 24f;
    private int lanes = 0;

    private static class Active {
        Danmaku.Comment c;
        int lane;
        float w;
        float size;
    }

    private final Runnable tick = new Runnable() {
        @Override public void run() {
            if (!running) return;
            step();
            invalidate();
            handler.postDelayed(this, TICK_MS);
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
        setClickable(false);
        paint.setAntiAlias(true);
        paint.setStyle(Paint.Style.FILL_AND_STROKE);
        paint.setStrokeWidth(2.5f);
        paint.setStrokeJoin(Paint.Join.ROUND);
    }

    public void setProvider(PositionProvider p) {
        provider = p;
    }

    public void setVideoView(View v) {
        videoView = v;
    }

    private int vx() { return (videoView != null) ? videoView.getLeft() : 0; }
    private int vy() { return (videoView != null) ? videoView.getTop() : 0; }
    private int vw() {
        return (videoView != null && videoView.getWidth() > 0) ? videoView.getWidth() : getWidth();
    }
    private int vh() {
        return (videoView != null && videoView.getHeight() > 0) ? videoView.getHeight() : getHeight();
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
            pollThread = new HandlerThread("danmaku-position");
            pollThread.start();
            pollHandler = new Handler(pollThread.getLooper());
            pollHandler.post(positionPoll);
            handler.post(tick);
        }
    }

    public void stop() {
        running = false;
        handler.removeCallbacks(tick);
        if (pollHandler != null) {
            pollHandler.removeCallbacks(positionPoll);
            pollHandler = null;
        }
        if (pollThread != null) {
            pollThread.quit();
            pollThread = null;
        }
    }

    private int pos() {
        return lastKnownPos;
    }

    private final Runnable positionPoll = new Runnable() {
        @Override public void run() {
            if (!running) return;
            if (provider != null) {
                try {
                    lastKnownPos = provider.positionMs();
                } catch (Exception ignored) {
                }
            }
            Handler h = pollHandler;
            if (h != null) h.postDelayed(this, TICK_MS);
        }
    };

    private float laneH() {
        return baseSize * 1.35f;
    }

    private void step() {
        updateMetrics();
        if (comments == null || vw() == 0 || lanes <= 0) return;
        int p = pos();
        if (lastPos >= 0 && (p < lastPos - 1200 || p > lastPos + 5000)) {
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

    private void spawn(Danmaku.Comment c) {
        float size = baseSize * c.scale;
        paint.setTextSize(size);
        Active a = new Active();
        a.c = c;
        a.size = size;
        a.w = paint.measureText(c.body);
        if (c.pos == 0) {
            for (int lane = 0; lane < lanes; lane++) {
                if (scrollLaneFree(lane)) {
                    a.lane = lane;
                    active.add(a);
                    return;
                }
            }
        } else {
            for (int lane = 0; lane < lanes; lane++) {
                if (fixedLaneFree(lane, c.pos)) {
                    a.lane = lane;
                    active.add(a);
                    return;
                }
            }
        }
    }

    private boolean scrollLaneFree(int lane) {
        int p = pos();
        for (Active o : active) {
            if (o.c.pos == 0 && o.lane == lane) {
                if (scrollX(o, p) + o.w > vx() + vw() - 30) return false;
            }
        }
        return true;
    }

    private boolean fixedLaneFree(int lane, int posKind) {
        for (Active o : active) {
            if (o.c.pos == posKind && o.lane == lane) return false;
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
        for (int pass = 0; pass < 2; pass++) {
            paint.setStyle(pass == 0 ? Paint.Style.STROKE : Paint.Style.FILL);
            if (pass == 0) paint.setColor(0xFF000000);
            for (Active a : active) {
                if (pass == 1) paint.setColor(a.c.color);
                paint.setTextSize(a.size);
                float x;
                float y;
                if (a.c.pos == 0) {
                    x = scrollX(a, p);
                    y = y0 + a.lane * laneH() + baseSize * 1.1f;
                } else if (a.c.pos == 1) {
                    x = x0 + (W - a.w) / 2f;
                    y = y0 + a.lane * laneH() + baseSize * 1.1f;
                } else {
                    x = x0 + (W - a.w) / 2f;
                    y = y0 + H - a.lane * laneH() - baseSize * 0.25f;
                }
                canvas.drawText(a.c.body, x, y, paint);
            }
        }
        canvas.restore();
    }
}
