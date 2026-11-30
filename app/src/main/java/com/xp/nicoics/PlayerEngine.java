package com.xp.nicoics;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;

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
    private final File tsFile;
    private final File doneFile;
    private volatile boolean cancelled = false;
    private volatile boolean finished = false;
    private volatile boolean failed = false;
    /** One-line description of the chosen streams, for error diagnosis. */
    public volatile String streamSummary = "";
    private Thread thread;

    public PlayerEngine(File cacheDir, String videoId) {
        this(cacheDir, videoId, false);
    }

    /** lowMode uses a separate cache file and asks WatchApi for the lightest stream. */
    public PlayerEngine(File cacheDir, String videoId, boolean lowMode) {
        this.videoId = videoId;
        this.lowMode = lowMode;
        String suffix = lowMode ? "_low" : "";
        this.tsFile = new File(cacheDir, "play_" + videoId + suffix + ".ts");
        this.doneFile = new File(cacheDir, "play_" + videoId + suffix + ".done");
    }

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
            return CACHE_VERSION.equals(Chars.decode(b, 0, n, "UTF-8"));
        } catch (Exception e) {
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
            // A stale marker (older build) must not survive: re-download.
            if (doneFile.exists()) doneFile.delete();
            if (tsFile.exists()) tsFile.delete();

            listener.onStatus(Res.get(R.string.engine_status_fetching_info,
                    GuestHttps.lastAttemptInfo));
            WatchApi.PlayInfo info = WatchApi.resolve(videoId, lowMode);
            listener.onStatus(Res.get(R.string.engine_status_playing,
                    info.title, info.videoId, info.audioId));

            byte[] vKey = fetchKey(info.video);
            byte[] aKey = (info.audio != null) ? fetchKey(info.audio) : null;
            byte[] vInit = GuestHttps.getBytes(info.video.initUrl);
            byte[] aInit = (info.audio != null) ? GuestHttps.getBytes(info.audio.initUrl) : null;
            TsMuxer.TrackInfo vInfo = TsMuxer.parseInit(vInit, true);
            TsMuxer.TrackInfo aInfo = (aInit != null) ? TsMuxer.parseInit(aInit, false) : null;
            if (vInfo.width > 0) {
                listener.onStatus(Res.get(R.string.engine_status_tracks,
                        vInfo.width, vInfo.height,
                        vInfo.profile, audioDescription(aInfo)));
            }

            int vCount = info.video.segments.size();
            int aCount = (info.audio != null) ? info.audio.segments.size() : 0;
            int total = Math.max(vCount, aCount);
            streamSummary = Res.get(R.string.engine_stream_summary,
                    info.videoId, info.audioId,
                    vInfo.width, vInfo.height,
                    vInfo.profile, audioDescription(aInfo), total);

            FileOutputStream fos = new FileOutputStream(tsFile);
            try {
                TsMuxer muxer = new TsMuxer(fos, vInfo, aInfo);
                boolean readySent = false;
                for (int i = 0; i < total; i++) {
                    if (cancelled) throw new IOException(Res.get(R.string.error_cancelled));
                    listener.onStatus(Res.get(R.string.engine_status_progress, i + 1, total));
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
                    if (!readySent) { readySent = true; listener.onReady(); }
                }
            } finally {
                fos.close();
            }
            if (cancelled) throw new IOException(Res.get(R.string.error_cancelled));
            // mark complete, stamped with the cache version
            FileOutputStream m = new FileOutputStream(doneFile);
            m.write(CACHE_VERSION.getBytes("UTF-8"));
            m.close();
            finished = true;
            listener.onDone(tsFile);
        } catch (Exception e) {
            failed = true;
            if (!cancelled) listener.onError(e.getMessage());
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
        try {
            return GuestHttps.getBytes(url);
        } catch (IOException e) {
            return GuestHttps.getBytes(url);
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
            throw new IOException(Res.get(R.string.error_decrypt_failed, e.getMessage()));
        }
    }
}
