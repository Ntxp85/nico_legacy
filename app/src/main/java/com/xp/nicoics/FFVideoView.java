package com.xp.nicoics;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Rect;
import android.util.AttributeSet;
import android.view.View;

/** Draws the current decoded Bitmap fitted (letterboxed) into the view.
 *  The FFPlayerActivity sets the bitmap; this view only paints it. */
public class FFVideoView extends View {
    private Bitmap bitmap;
    private final Paint paint = new Paint();
    private final Rect dst = new Rect();

    {
        // Bilinear filtering when the decoded frame is scaled up to
        // the screen: nearest-neighbour made 360p on the IS03's
        // 480x800 screen look blocky ("がびがび").
        paint.setFilterBitmap(true);
    }

    public FFVideoView(Context c) { super(c); }
    public FFVideoView(Context c, AttributeSet a) { super(c, a); }

    public void setBitmap(Bitmap b) { bitmap = b; }

    /** The rect the picture actually occupies inside this view
     *  (fit-center letterbox), in view coordinates. Used only for
     *  drawing the bitmap itself; the danmaku overlay deliberately
     *  does NOT align to this — it covers the full screen, bars
     *  included (see DanmakuView's geometry rule). */
    public Rect getPictureRect() {
        Rect r = new Rect(0, 0, getWidth(), getHeight());
        Bitmap b = bitmap;
        if (b == null || getWidth() == 0 || getHeight() == 0) return r;
        int vw = getWidth(), vh = getHeight();
        int bw = b.getWidth(), bh = b.getHeight();
        int w = vw, h = vw * bh / bw;
        if (h > vh) { h = vh; w = vh * bw / bh; }
        r.set((vw - w) / 2, (vh - h) / 2, (vw - w) / 2 + w, (vh - h) / 2 + h);
        return r;
    }

    @Override protected void onDraw(Canvas canvas) {
        super.onDraw(canvas);
        canvas.drawColor(0xFF000000);
        Bitmap b = bitmap;
        if (b == null || getWidth() == 0 || getHeight() == 0) return;
        dst.set(getPictureRect());
        canvas.drawBitmap(b, null, dst, paint);
    }
}
