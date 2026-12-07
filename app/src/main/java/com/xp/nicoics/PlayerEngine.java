package com.xp.nicoics;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

public class PlayerEngine {
    public interface Listener {
        void onStatus(String text);
        void onProgress(int done, int total);
        void onReady();
        void onDone(File tsFile);
        void onError(String message);
    }

    private static final String CACHE_VERSION = "2";

    private static final long CACHE_BUDGET_BYTES = 60L * 1024 * 1024;

    private static final int SEGMENT_ATTEMPTS = 3;
    private static final long SEGMENT_RETRY_PAUSE_MS = 400;

    private final String videoId;
    private final boolean lowMode;
    private final File tsFile;
    private final File doneFile;
    private volatile boolean cancelled = false;
    private volatile boolean finished = false;
    private volatile boolean failed = false;
    public volatile String streamSummary = "";
    public volatile int durationMs = 0;
    private Thread thread;
    private final File cacheDir;

    public PlayerEngine(File cacheDir, String videoId) {
        this(cacheDir, videoId, false);
    }

    public PlayerEngine(File cacheDir, String videoId, boolean lowMode) {
        this.cacheDir = cacheDir;
        this.videoId = videoId;
        this.lowMode = lowMode;
        String suffix = lowMode ? "_low" : "";
        this.tsFile = new File(cacheDir, "play_" + videoId + suffix + ".ts");
        this.doneFile = new File(cacheDir, "play_" + videoId + suffix + ".done");
    }

    public File getTsFile() { return tsFile; }
    public boolean isFinished() { return finished || failed; }

    public boolean isComplete() {
        if (!doneFile.exists()) return false;
        try {
            byte[] b = new byte[16];
            java.io.FileInputStream in = new java.io.FileInputStream(doneFile);
            int n = in.read(b);
            in.close();
            if (n <= 0) return false;
            return CACHE_VERSION.equals(Chars.decode(b, 0, n, "UTF-8"));
        } catch (Exception ignored) {
            return false;
        }
    }

    public void start(final Listener listener) {
        thread = new Thread(new Runnable() {
            @Override public void run() { produce(listener); }
        }, "nicoics-player");
        thread.start();
    }

    public void cancel() {
        cancelled = true;
        if (thread != null) thread.interrupt();
    }

    private void produce(Listener listener) {
        try {
            if (isComplete()) {
                finished = true;
                listener.onDone(tsFile);
                return;
            }
            if (doneFile.exists()) doneFile.delete();
            if (tsFile.exists()) tsFile.delete();

            listener.onStatus(Res.get(R.string.engine_status_fetching_info));
            WatchApi.PlayInfo info = WatchApi.resolve(videoId, lowMode);
            if (info.durationMs > 0) durationMs = info.durationMs;
            listener.onStatus(Res.get(R.string.engine_status_playing));

            byte[] vKey = fetchKey(info.video);
            byte[] aKey = (info.audio != null) ? fetchKey(info.audio) : null;
            byte[] vInit = GuestHttps.getBytes(info.video.initUrl);
            byte[] aInit = (info.audio != null) ? GuestHttps.getBytes(info.audio.initUrl) : null;
            TsMuxer.TrackInfo vInfo = TsMuxer.parseInit(vInit, true);
            TsMuxer.TrackInfo aInfo = (aInit != null) ? TsMuxer.parseInit(aInit, false) : null;
            int vCount = info.video.segments.size();
            int aCount = (info.audio != null) ? info.audio.segments.size() : 0;
            if (vInfo.width > 0) {
            }
            int total = Math.max(vCount, aCount);
            streamSummary = Res.get(R.string.engine_stream_summary, info.videoId,
                    info.audioId, vInfo.width, vInfo.height, vInfo.profile,
                    audioDescription(aInfo), total);

            FileOutputStream fos = new FileOutputStream(tsFile);
            try {
                TsMuxer muxer = new TsMuxer(fos, vInfo, aInfo);
                boolean readySent = false;
                for (int i = 0; i < total; i++) {
                    if (cancelled) throw new IOException(Res.get(R.string.error_cancelled));
                    listener.onProgress(i + 1, total);
                    byte[] vSeg = null, aSeg = null;
                    TsMuxer.SegmentSamples vSamples = null, aSamples = null;
                    if (i < vCount) {
                        vSeg = decrypt(fetchWithRetry(info.video.segments.get(i)), vKey, info.video.keyIv, i);
                        vSamples = TsMuxer.parseSegment(vSeg);
                    }
                    if (info.audio != null && i < aCount) {
                        aSeg = decrypt(fetchWithRetry(info.audio.segments.get(i)), aKey, info.audio.keyIv, i);
                        aSamples = TsMuxer.parseSegment(aSeg);
                    }
                    muxer.writeSegmentPair(vSeg, vSamples, aSeg, aSamples);
                    if (!readySent) {
                        readySent = true;
                        listener.onReady();
                    }
                }
            } finally {
                fos.close();
            }
            if (cancelled) throw new IOException(Res.get(R.string.error_cancelled));
            FileOutputStream m = new FileOutputStream(doneFile);
            m.write(CACHE_VERSION.getBytes("UTF-8"));
            m.close();
            finished = true;
            trimCache(cacheDir, tsFile);
            listener.onDone(tsFile);
        } catch (Exception e) {
            failed = true;
            if (!cancelled) listener.onError(Text.errorName(e));
        }
    }

    private static String audioDescription(TsMuxer.TrackInfo aInfo) {
        return (aInfo != null)
                ? Res.get(R.string.engine_audio_rate, aInfo.sampleRate)
                : Res.get(R.string.engine_audio_none);
    }

    private byte[] fetchKey(WatchApi.Track track) throws IOException {
        if (track.keyUrl == null) return null;
        byte[] key = GuestHttps.getBytes(track.keyUrl);
        if (key.length != 16) {
            throw new IOException(Res.get(R.string.error_key_length, key.length));
        }
        return key;
    }

    private byte[] fetchWithRetry(String url) throws IOException {
        IOException last = null;
        for (int attempt = 1; attempt <= SEGMENT_ATTEMPTS; attempt++) {
            try {
                return GuestHttps.getBytes(url);
            } catch (IOException e) {
                last = e;
                if (attempt < SEGMENT_ATTEMPTS) {
                    try {
                        Thread.sleep(SEGMENT_RETRY_PAUSE_MS * attempt);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        }
        throw last;
    }

    private byte[] decrypt(byte[] data, byte[] key, byte[] iv, int segmentIndex) throws IOException {
        if (key == null) return data;
        byte[] useIv = iv;
        if (useIv == null) {
            useIv = new byte[16];
            long seq = segmentIndex + 1L;
            for (int i = 15; i >= 8; i--) { useIv[i] = (byte) (seq & 0xFF); seq >>= 8; }
        }
        try {
            Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(useIv));
            return c.doFinal(data);
        } catch (Exception e) {
            throw new IOException(Res.get(R.string.error_decrypt_failed, Text.errorName(e)));
        }
    }

    static long cacheBytes(File dir) {
        if (dir == null) return 0;
        File[] all = dir.listFiles();
        if (all == null) return 0;
        long total = 0;
        for (File f : all) {
            String name = f.getName();
            if (name.startsWith("play_") && (name.endsWith(".ts") || name.endsWith(".done"))) {
                total += f.length();
            }
        }
        return total;
    }

    static long clearCache(File dir) {
        if (dir == null) return 0;
        File[] all = dir.listFiles();
        if (all == null) return 0;
        long freed = 0;
        for (File f : all) {
            String name = f.getName();
            if (name.startsWith("play_") && (name.endsWith(".ts") || name.endsWith(".done"))) {
                long len = f.length();
                if (f.delete()) freed += len;
            }
        }
        return freed;
    }

    private static void trimCache(File dir, File keep) {
        if (dir == null) return;
        File[] all = dir.listFiles();
        if (all == null) return;

        ArrayList<File> done = new ArrayList<>();
        long total = 0;
        for (File f : all) {
            String name = f.getName();
            if (name.startsWith("play_") && name.endsWith(".ts")) {
                File marker = new File(dir, name.substring(0, name.length() - 3) + ".done");
                if (marker.exists()) {
                    done.add(f);
                    total += f.length();
                }
            }
        }
        if (total <= CACHE_BUDGET_BYTES) return;

        Collections.sort(done, new Comparator<File>() {
            @Override public int compare(File a, File b) {
                long d = a.lastModified() - b.lastModified();
                return (d < 0) ? -1 : (d > 0 ? 1 : 0);
            }
        });
        for (File f : done) {
            if (total <= CACHE_BUDGET_BYTES) break;
            if (keep != null && f.getAbsolutePath().equals(keep.getAbsolutePath())) continue;
            long len = f.length();
            String name = f.getName();
            File marker = new File(dir, name.substring(0, name.length() - 3) + ".done");
            if (f.delete()) {
                marker.delete();
                total -= len;
            }
        }
    }
}
