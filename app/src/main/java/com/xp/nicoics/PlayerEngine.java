package com.xp.nicoics;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.OutputStreamWriter;
import java.io.PrintWriter;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Downloads domand HLS tracks for one video, decrypts the CMAF segments and
 * transmuxes them into a growing MPEG-TS file in the cache directory. The
 * local StreamServer serves that file to the VideoView while it grows.
 */
public class PlayerEngine {

    public interface Listener {
        void onStatus(String text);
        void onReady();
        void onDone(File tsFile);
        void onError(String message);
    }

    // Cache format version. Bump this whenever the transmuxer or the cache
    // layout changes: a .done file from an older build must not be trusted,
    // because a stale cache can keep replaying a file the device rejects.
    private static final String CACHE_VERSION = "2";

    private final String videoId;
    private final boolean lowMode;
    /** WatchApi target height (>0 height, 0 lowest, -1 legacy standard). */
    private final int targetHeight;
    /** MP4 output for Android 2.x players (no MPEG-TS demuxer there). */
    private final boolean mp4Mode;
    private final File cacheDir;
    private final File tsFile;
    private final File doneFile;
    private volatile boolean cancelled = false;
    private volatile boolean finished = false;
    private volatile boolean failed = false;
    /** Set when the muxing side stops, so the fetcher does not block forever on a full queue. */
    private volatile boolean abortFetch = false;
    private Thread fetchThread;
    /** One-line description of the chosen streams, for error diagnosis. */
    public volatile String streamSummary = "";
    private Thread thread;

    public PlayerEngine(File cacheDir, String videoId) {
        this(cacheDir, videoId, false, false);
    }

    /** lowMode uses a separate cache file and asks WatchApi for the lightest stream. */
    public PlayerEngine(File cacheDir, String videoId, boolean lowMode) {
        this(cacheDir, videoId, lowMode, false);
    }

    /** mp4Mode writes a plain MP4 (play_<id>.mp4) instead of an MPEG-TS. */
    public PlayerEngine(File cacheDir, String videoId, boolean lowMode, boolean mp4Mode) {
        this.cacheDir = cacheDir;
        this.videoId = videoId;
        this.lowMode = lowMode;
        this.mp4Mode = mp4Mode;
        this.targetHeight = lowMode ? 0 : -1;
        String suffix = lowMode ? "_low" : "";
        this.tsFile = new File(cacheDir, "play_" + videoId + suffix + (mp4Mode ? ".mp4" : ".ts"));
        this.doneFile = new File(cacheDir, "play_" + videoId + suffix + ".done");
    }

    /** Quality-mode constructor: separate cache file per mode, and the
     *  mode's target height is passed to WatchApi.resolve. */
    public PlayerEngine(File cacheDir, String videoId, int qualityMode, boolean mp4Mode) {
        this.cacheDir = cacheDir;
        this.videoId = videoId;
        this.lowMode = qualityMode == Quality.LOWEST;
        this.mp4Mode = mp4Mode;
        this.targetHeight = Quality.targetHeight(qualityMode);
        String suffix = Quality.suffix(qualityMode);
        this.tsFile = new File(cacheDir, "play_" + videoId + suffix + (mp4Mode ? ".mp4" : ".ts"));
        this.doneFile = new File(cacheDir, "play_" + videoId + suffix + ".done");
    }

    public boolean isMp4Mode() { return mp4Mode; }

    public File getTsFile() { return tsFile; }
    public boolean isFinished() { return finished || failed; }

    /** Complete only if the marker file carries the current cache version. */
    public boolean isComplete() {
        if (!doneFile.exists()) return false;
        try {
            byte[] b = new byte[16];
            java.io.FileInputStream in = new java.io.FileInputStream(doneFile);
            int n = in.read(b);
            in.close();
            if (n <= 0) return false;
            return CACHE_VERSION.equals(new String(b, 0, n, "UTF-8"));
        } catch (Exception e) {
            return false;
        }
    }

    public void start(final Listener listener) {
        thread = new Thread(new Runnable() {
            @Override public void run() {
                try {
                    produce(listener);
                } catch (Throwable t) {
                    // Errors (e.g. OutOfMemoryError) escape catch(Exception)
                    // in produce() and kill the process with a Sorry dialog;
                    // preserve the stack trace in the cache dir for diagnosis.
                    t.printStackTrace();
                    try {
                        FileOutputStream f = new FileOutputStream(
                                new File(cacheDir, "crash.txt"));
                        PrintWriter pw = new PrintWriter(new OutputStreamWriter(f, "UTF-8"));
                        t.printStackTrace(pw);
                        pw.close();
                        f.close();
                    } catch (Exception ignored) {}
                    if (!cancelled) listener.onError(t.toString());
                }
            }
        }, "nicoics-player");
        thread.start();
    }

    public void cancel() {
        cancelled = true;
        abortFetch = true;
        if (thread != null) thread.interrupt();
        if (fetchThread != null) fetchThread.interrupt();
    }

    /** One segment pair, fetched + decrypted + parsed by the fetcher thread. */
    private static class Pair {
        byte[] vSeg;
        TsMuxer.SegmentSamples vSamples;
        byte[] aSeg;
        TsMuxer.SegmentSamples aSamples;
        Exception error;
    }

    private void produce(Listener listener) {
        try {
            if (isComplete()) {
                finished = true;
                listener.onDone(tsFile);
                return;
            }
            // A stale marker (older build) must not survive: re-download.
            if (doneFile.exists()) doneFile.delete();
            if (tsFile.exists()) tsFile.delete();

            listener.onStatus("視聴情報を取得中… " + GuestHttps.lastAttemptInfo);
            WatchApi.PlayInfo info = WatchApi.resolve(videoId, targetHeight);
            listener.onStatus("「" + info.title + "」 " + info.videoId + " / " + info.audioId);

            byte[] vKey = fetchKey(info.video);
            byte[] aKey = (info.audio != null) ? fetchKey(info.audio) : null;
            byte[] vInit = GuestHttps.getBytes(info.video.initUrl);
            byte[] aInit = (info.audio != null) ? GuestHttps.getBytes(info.audio.initUrl) : null;
            TsMuxer.TrackInfo vInfo = TsMuxer.parseInit(vInit, true);
            TsMuxer.TrackInfo aInfo = (aInit != null) ? TsMuxer.parseInit(aInit, false) : null;
            if (vInfo.width > 0) {
                listener.onStatus("映像 " + vInfo.width + "x" + vInfo.height
                        + " (profile " + vInfo.profile + ") / 音声 "
                        + ((aInfo != null) ? (aInfo.sampleRate + "Hz") : "なし"));
            }

            int vCount = info.video.segments.size();
            int aCount = (info.audio != null) ? info.audio.segments.size() : 0;
            int total = Math.max(vCount, aCount);
            streamSummary = info.videoId + " / " + info.audioId
                    + " / 映像 " + vInfo.width + "x" + vInfo.height + " (profile " + vInfo.profile + ")"
                    + " / 音声 " + ((aInfo != null) ? (aInfo.sampleRate + "Hz") : "なし")
                    + " / " + total + "セグメント";

            // Prefetch pipeline: a fetcher thread downloads + decrypts +
            // parses segment pairs a few steps ahead into a bounded queue
            // while this thread transmuxes in order. On a slow device the
            // network wait and the CPU work overlap instead of adding up,
            // which is most of the startup delay on Android 2.x.
            final WatchApi.PlayInfo fInfo = info;
            final byte[] fVKey = vKey;
            final byte[] fAKey = aKey;
            final int fVCount = vCount;
            final int fACount = aCount;
            final int fTotal = total;
            // Cumulative start time (ms) of each segment, for the
            // download-lead throttle below.
            final long[] fCumMs = new long[fTotal + 1];
            for (int i = 0; i < fTotal; i++) {
                double d = 6.0;
                if (i < fInfo.video.segmentDurations.size()) {
                    d = fInfo.video.segmentDurations.get(i);
                }
                fCumMs[i + 1] = fCumMs[i] + (long) (d * 1000);
            }
            final ArrayBlockingQueue<Pair> queue = new ArrayBlockingQueue<Pair>(3);
            abortFetch = false;
            fetchThread = new Thread(new Runnable() {
                @Override public void run() {
                    boolean prioDropped = false;
                    for (int i = 0; i < fTotal; i++) {
                        if (cancelled || abortFetch) return;
                        // While the FF player is running, don't let the
                        // download race far ahead of the playback position:
                        // on a single-core device this thread's TLS + AES +
                        // parsing work starves the software decoder
                        // (seen on the IS03 as ~8fps for the first ~30 s,
                        // recovering to 30fps once the download burst ends).
                        if (i >= 3 && PlayClock.isActiveFresh()) {
                            if (!prioDropped) {
                                try {
                                    android.os.Process.setThreadPriority(
                                            android.os.Process.THREAD_PRIORITY_BACKGROUND);
                                } catch (Exception ignored) {}
                                prioDropped = true;
                            }
                            while (!cancelled && !abortFetch && PlayClock.isActiveFresh()
                                    && fCumMs[i] - PlayClock.positionMs > 75000) {
                                try {
                                    Thread.sleep(400);
                                } catch (InterruptedException e) {
                                    return;
                                }
                            }
                        }
                        Pair p = new Pair();
                        try {
                            if (i < fVCount) {
                                p.vSeg = decrypt(fetchWithRetry(fInfo.video.segments.get(i)),
                                        fVKey, fInfo.video.keyIv, i);
                                p.vSamples = TsMuxer.parseSegment(p.vSeg);
                            }
                            if (fInfo.audio != null && i < fACount) {
                                p.aSeg = decrypt(fetchWithRetry(fInfo.audio.segments.get(i)),
                                        fAKey, fInfo.audio.keyIv, i);
                                p.aSamples = TsMuxer.parseSegment(p.aSeg);
                            }
                        } catch (Exception e) {
                            p.error = e;
                        }
                        // Deliver in order even on error; bail out if the
                        // muxing side has gone away.
                        try {
                            while (!queue.offer(p, 200, TimeUnit.MILLISECONDS)) {
                                if (cancelled || abortFetch) return;
                            }
                        } catch (InterruptedException e) {
                            return;
                        }
                        if (p.error != null) return;
                    }
                }
            }, "nicoics-fetch");
            fetchThread.start();

            FileOutputStream fos = null;
            TsMuxer muxer = null;
            Mp4Muxer mp4Muxer = null;
            boolean muxOk = false;
            if (mp4Mode) {
                mp4Muxer = new Mp4Muxer(tsFile, vInfo, aInfo);
            } else {
                fos = new FileOutputStream(tsFile);
                muxer = new TsMuxer(fos, vInfo, aInfo);
            }
            try {
                boolean readySent = false;
                for (int i = 0; i < total; i++) {
                    if (cancelled) throw new IOException("キャンセルされました");
                    listener.onStatus("ダウンロード・変換中 " + (i + 1) + "/" + total + " セグメント");
                    Pair p = null;
                    while (p == null) {
                        if (cancelled) throw new IOException("キャンセルされました");
                        try {
                            p = queue.poll(500, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            if (cancelled) throw new IOException("キャンセルされました");
                        }
                    }
                    if (p.error != null) {
                        if (p.error instanceof IOException) throw (IOException) p.error;
                        throw new IOException(String.valueOf(p.error.getMessage()));
                    }
                    if (mp4Muxer != null) {
                        mp4Muxer.writeSegmentPair(p.vSeg, p.vSamples, p.aSeg, p.aSamples);
                    } else {
                        muxer.writeSegmentPair(p.vSeg, p.vSamples, p.aSeg, p.aSamples);
                    }
                    // Release the pair's segment bytes promptly: the fetcher
                    // queue holds up to 3 pairs and the muxer keeps per-sample
                    // tables, so holding finished pairs costs heap right when
                    // finish() needs it most (moov construction).
                    p.vSeg = null;
                    p.aSeg = null;
                    if (!readySent) { readySent = true; listener.onReady(); }
                }
                muxOk = true;
            } finally {
                abortFetch = true;
                if (fetchThread != null) fetchThread.interrupt();
                if (fos != null) fos.close();
                if (mp4Muxer != null) {
                    // The moov box is written only for a complete download;
                    // a partial MP4 has no moov and is deleted next start.
                    if (muxOk && !cancelled) mp4Muxer.finish();
                    else mp4Muxer.abort();
                }
            }
            if (cancelled) throw new IOException("キャンセルされました");
            // mark complete, stamped with the cache version
            FileOutputStream m = new FileOutputStream(doneFile);
            m.write(CACHE_VERSION.getBytes("UTF-8"));
            m.close();
            finished = true;
            listener.onDone(tsFile);
        } catch (Exception e) {
            failed = true;
            e.printStackTrace();
            if (!cancelled) listener.onError(e.getMessage() != null ? e.getMessage() : e.toString());
        }
    }

    private byte[] fetchKey(WatchApi.Track track) throws IOException {
        if (track.keyUrl == null) return null;
        byte[] key = GuestHttps.getBytes(track.keyUrl);
        if (key.length != 16) throw new IOException("鍵の長さが不正です: " + key.length);
        return key;
    }

    private byte[] fetchWithRetry(String url) throws IOException {
        // Segments are the large bodies: fetch them resumably so a
        // connection that dies mid-body continues where it stopped
        // instead of restarting the segment from zero.
        try {
            return GuestHttps.getBytesResumable(url);
        } catch (IOException e) {
            return GuestHttps.getBytesResumable(url);
        }
    }

    private byte[] decrypt(byte[] data, byte[] key, byte[] iv, int segmentIndex) throws IOException {
        if (key == null) return data;
        byte[] useIv = iv;
        if (useIv == null) {
            // HLS default: IV = media sequence number (segment index + 1 here, playlists start at 1)
            useIv = new byte[16];
            long seq = segmentIndex + 1L;
            for (int i = 15; i >= 8; i--) { useIv[i] = (byte) (seq & 0xFF); seq >>= 8; }
        }
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(useIv));
            return c.doFinal(data);
        } catch (Exception e) {
            throw new IOException("セグメント復号に失敗: " + e.getMessage());
        }
    }
}
